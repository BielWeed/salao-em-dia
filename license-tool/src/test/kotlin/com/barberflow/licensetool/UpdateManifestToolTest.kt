package com.barberflow.licensetool

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipalNotFoundException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateManifestToolTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val fixedNow: Instant = Instant.parse("2026-12-16T15:00:00Z")
    private val releaseUrl = "https://github.com/BielWeed/bgod/releases/download/v0.5.0/android-app-release.apk"

    private fun writeAgpMetadata(
        file: File,
        applicationId: String = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
        versionCode: Int = 6,
        versionName: String = "0.5.0",
        outputFile: String = "android-app-release.apk",
    ): File {
        val json = """
            {
              "version": 3,
              "artifactType": {
                "type": "APK",
                "kind": "Directory"
              },
              "applicationId": "$applicationId",
              "variantName": "release",
              "elements": [
                {
                  "type": "SINGLE",
                  "filters": [],
                  "attributes": [],
                  "versionCode": $versionCode,
                  "versionName": "$versionName",
                  "outputFile": "$outputFile"
                }
              ],
              "elementType": "File",
              "minSdkVersionForDexing": 26
            }
        """.trimIndent()
        file.writeText(json, Charsets.UTF_8)
        return file
    }

    private fun writeFakeApk(file: File, content: ByteArray = "fake-apk-release-bytes-v6".toByteArray()): File {
        file.writeBytes(content)
        return file
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun updateVault_createWritesPairRefusesOverwriteAndNeverPrintsPrivate() {
        val dir = File(tempFolder.root, "cofre-update")
        val out1 = ByteArrayOutputStream()
        val err1 = ByteArrayOutputStream()

        val exit1 = runCli(
            args = arrayOf("atualizacao-chaves", "--pasta", dir.absolutePath),
            out = PrintStream(out1, true, Charsets.UTF_8),
            err = PrintStream(err1, true, Charsets.UTF_8),
        )

        assertEquals(0, exit1)
        assertEquals("", err1.toString(Charsets.UTF_8))

        val outLines = out1.toString(Charsets.UTF_8).trim().lines()
        assertEquals("atualizacao-chaves deve imprimir apenas a chave pública X.509 base64", 1, outLines.size)
        val publicBase64 = outLines[0]

        val publicKey = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(publicBase64)),
        ) as ECPublicKey
        requireP256(publicKey.params)

        val pkFile = File(dir, UpdateKeyVault.PRIVATE_KEY_FILE)
        val pubFile = File(dir, UpdateKeyVault.PUBLIC_KEY_FILE)
        assertTrue("chave-atualizacao.pk8 deve existir no cofre", pkFile.isFile)
        assertEquals("chave-atualizacao.pk8", pkFile.name)
        assertTrue("chave-atualizacao.pub deve existir no cofre", pubFile.isFile)
        assertEquals("chave-atualizacao.pub", pubFile.name)

        val pubContent = Files.readString(pubFile.toPath(), Charsets.UTF_8)
        assertEquals("chave-atualizacao.pub deve ter uma única linha com o SPKI base64", publicBase64, pubContent)
        assertFalse("chave-atualizacao.pub não deve conter quebras de linha", pubContent.contains('\n') || pubContent.contains('\r'))

        val vault = UpdateKeyVault(dir)
        val loadedPublic = vault.loadPublicKey()
        assertEquals(publicBase64, Base64.getEncoder().encodeToString(loadedPublic.encoded))

        val pkBytes = pkFile.readBytes()
        val loadedPrivate = vault.loadPrivateKey()
        val combined1 = out1.toString(Charsets.UTF_8) + "\n" + err1.toString(Charsets.UTF_8) + "\n" + pubContent
        assertPrivateMaterialAbsent(combined1, pkBytes, loadedPrivate.s.toString(16))

        // Recusa sobrescrever sem alterar os arquivos originais.
        val originalPkHash = MessageDigest.getInstance("SHA-256").digest(pkBytes)
        val out2 = ByteArrayOutputStream()
        val err2 = ByteArrayOutputStream()
        val exit2 = runCli(
            args = arrayOf("atualizacao-chaves", "--pasta", dir.absolutePath),
            out = PrintStream(out2, true, Charsets.UTF_8),
            err = PrintStream(err2, true, Charsets.UTF_8),
        )
        assertEquals(1, exit2)
        assertEquals("", out2.toString(Charsets.UTF_8))
        assertTrue(err2.toString(Charsets.UTF_8).contains("Já existe", ignoreCase = true))
        assertArrayEquals(originalPkHash, MessageDigest.getInstance("SHA-256").digest(pkFile.readBytes()))
        assertEquals(publicBase64, Files.readString(pubFile.toPath(), Charsets.UTF_8))
    }

    @Test
    fun updateVault_createRefusesWhenOnlyPk8OrOnlyPubExists() {
        // Quando só .pk8 existe: recusa sem criar .pub nem alterar .pk8.
        val onlyPkDir = File(tempFolder.root, "cofre-so-pk8").apply { mkdirs() }
        val existingPk = File(onlyPkDir, UpdateKeyVault.PRIVATE_KEY_FILE).apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val missingPub = File(onlyPkDir, UpdateKeyVault.PUBLIC_KEY_FILE)

        val errPk = assertThrows(IllegalStateException::class.java) {
            UpdateKeyVault(onlyPkDir).create()
        }
        assertTrue(errPk.message!!.contains("Já existe", ignoreCase = true))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), existingPk.readBytes())
        assertFalse("não deve criar .pub quando .pk8 já existe", missingPub.exists())

        // Quando só .pub existe: recusa sem criar .pk8 nem alterar .pub.
        val onlyPubDir = File(tempFolder.root, "cofre-so-pub").apply { mkdirs() }
        val existingPub = File(onlyPubDir, UpdateKeyVault.PUBLIC_KEY_FILE).apply { writeText("conteudo-existente", Charsets.UTF_8) }
        val missingPk = File(onlyPubDir, UpdateKeyVault.PRIVATE_KEY_FILE)

        val errPub = assertThrows(IllegalStateException::class.java) {
            UpdateKeyVault(onlyPubDir).create()
        }
        assertTrue(errPub.message!!.contains("Já existe", ignoreCase = true))
        assertEquals("conteudo-existente", existingPub.readText(Charsets.UTF_8))
        assertFalse("não deve criar .pk8 quando .pub já existe", missingPk.exists())
    }

    @Test
    fun updateVault_createDeletesPk8WhenWritingPubFails() {
        val dir = File(tempFolder.root, "cofre-rollback")
        val vault = UpdateKeyVault(dir) { _, _ ->
            throw IOException("Falha simulada ao gravar chave-atualizacao.pub")
        }

        assertThrows(IOException::class.java) {
            vault.create()
        }

        assertFalse(
            "chave-atualizacao.pk8 recém-criada deve ser apagada se a escrita do .pub falhar",
            File(dir, UpdateKeyVault.PRIVATE_KEY_FILE).exists(),
        )
        assertFalse(File(dir, UpdateKeyVault.PUBLIC_KEY_FILE).exists())
    }

    @Test
    fun updateVault_createPreservesCleanupSuppressedWhenPk8DeleteFailsAfterExists() {
        val dir = File(tempFolder.root, "cofre-race-suppressed")
        val vault = UpdateKeyVault(dir) { pubPath, _ ->
            Files.writeString(pubPath, "chave-publica-vencedora", Charsets.UTF_8)
            val pkPath = File(dir, UpdateKeyVault.PRIVATE_KEY_FILE).toPath()
            Files.delete(pkPath)
            Files.createDirectory(pkPath)
            Files.writeString(pkPath.resolve("bloqueio"), "x", Charsets.UTF_8)
            throw FileAlreadyExistsException(pubPath.toString())
        }

        val err = assertThrows(IllegalStateException::class.java) {
            vault.create()
        }

        assertTrue(err.message!!.contains("Já existe uma chave de atualização"))
        assertEquals(1, err.suppressed.size)
        assertTrue(
            "esperava DirectoryNotEmptyException como suppressed, veio ${err.suppressed[0]}",
            err.suppressed[0] is DirectoryNotEmptyException,
        )
        assertEquals(
            "chave-publica-vencedora",
            Files.readString(File(dir, UpdateKeyVault.PUBLIC_KEY_FILE).toPath(), Charsets.UTF_8),
        )
    }

    @Test
    fun updateVault_createSetsRestrictedPermissionsOnNewDirAndPrivateKey() {
        val dir = File(tempFolder.root, "cofre-update-permissoes")
        UpdateKeyVault(dir).create()
        val pkFile = File(dir, UpdateKeyVault.PRIVATE_KEY_FILE)
        val views = dir.toPath().fileSystem.supportedFileAttributeViews()

        if ("posix" in views) {
            val dirPerms = Files.getFileAttributeView(dir.toPath(), PosixFileAttributeView::class.java)
                ?.readAttributes()?.permissions()
            val filePerms = Files.getFileAttributeView(pkFile.toPath(), PosixFileAttributeView::class.java)
                ?.readAttributes()?.permissions()
            assertEquals("rwx------", PosixFilePermissions.toString(dirPerms))
            assertEquals("rw-------", PosixFilePermissions.toString(filePerms))
        } else if ("acl" in views) {
            val dirView = Files.getFileAttributeView(dir.toPath(), AclFileAttributeView::class.java)
            val fileView = Files.getFileAttributeView(pkFile.toPath(), AclFileAttributeView::class.java)
            val currentUser = System.getProperty("user.name")?.takeIf { it.isNotBlank() }?.let {
                try {
                    dir.toPath().fileSystem.userPrincipalLookupService.lookupPrincipalByName(it)
                } catch (_: UserPrincipalNotFoundException) {
                    null
                }
            }
            val allowedDir = setOfNotNull(dirView.owner, currentUser)
            val allowedFile = setOfNotNull(fileView.owner, currentUser)
            assertTrue(dirView.acl.isNotEmpty() && dirView.acl.all { it.principal() in allowedDir })
            assertTrue(fileView.acl.isNotEmpty() && fileView.acl.all { it.principal() in allowedFile })
            assertTrue(fileView.acl.all { AclEntryPermission.DELETE in it.permissions() })
        }
    }

    @Test
    fun updateVault_loadPublicKeyRejectsMismatchedPairAndInvalidPub() {
        val dirA = File(tempFolder.root, "cofre-par-a")
        val dirB = File(tempFolder.root, "cofre-par-b")
        UpdateKeyVault(dirA).create()
        val publicB = UpdateKeyVault(dirB).create()

        // Substitui o .pub de A pelo .pub de B (par trocado).
        File(dirA, UpdateKeyVault.PUBLIC_KEY_FILE).writeText(publicB, Charsets.UTF_8)

        val mismatchError = assertThrows(IllegalStateException::class.java) {
            UpdateKeyVault(dirA).loadPublicKey()
        }
        assertTrue(
            "mensagem esperada para par trocado, veio: ${mismatchError.message}",
            mismatchError.message!!.contains("A chave pública não corresponde à privada desta pasta"),
        )

        // CLI também recusa o par trocado e não cria manifesto.
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val metadata = writeAgpMetadata(File(tempFolder.root, "output-metadata.json"))
        val output = File(tempFolder.root, "manifest-par-trocado.json")
        val err = ByteArrayOutputStream()
        val exitCode = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", metadata.absolutePath,
                "--url", releaseUrl,
                "--primeira",
                "--saida", output.absolutePath,
                "--pasta", dirA.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(1, exitCode)
        assertTrue(err.toString(Charsets.UTF_8).contains("A chave pública não corresponde à privada desta pasta"))
        assertFalse(output.exists())

        // .pub com outra curva (P-384) é recusado.
        val p384Pub = Base64.getEncoder().encodeToString(
            KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp384r1"))
            }.generateKeyPair().public.encoded,
        )
        File(dirA, UpdateKeyVault.PUBLIC_KEY_FILE).writeText(p384Pub, Charsets.UTF_8)
        assertThrows(IllegalStateException::class.java) {
            UpdateKeyVault(dirA).loadPublicKey()
        }

        // .pub ausente é recusado com erro claro.
        assertTrue(File(dirA, UpdateKeyVault.PUBLIC_KEY_FILE).delete())
        val missingError = assertThrows(IllegalStateException::class.java) {
            UpdateKeyVault(dirA).loadPublicKey()
        }
        assertTrue(missingError.message!!.contains("chave-atualizacao.pub"))
    }

    @Test
    fun cli_atualizacaoManifesto_readsAgpMetadataComputesSha256SignsAndSelfVerifies() {
        val dir = File(tempFolder.root, "cofre-manifesto")
        val publicBase64 = UpdateKeyVault(dir).create()
        val apkBytes = "barber-flow-release-0.5.0".toByteArray(Charsets.UTF_8)
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"), apkBytes)
        val metadata = writeAgpMetadata(File(tempFolder.root, "output-metadata.json"), versionCode = 6, versionName = "0.5.0")
        val output = File(tempFolder.root, "saida/manifest.json")

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exitCode = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", metadata.absolutePath,
                "--url", releaseUrl,
                "--primeira",
                "--saida", output.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(out, true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
            clock = { fixedNow },
        )

        assertEquals("erro inesperado: ${err.toString(Charsets.UTF_8)}", 0, exitCode)
        assertEquals("", err.toString(Charsets.UTF_8))
        assertTrue(output.isFile)

        val envelopeText = Files.readString(output.toPath(), Charsets.UTF_8)
        val verified = UpdateManifestValidator.verifyEnvelope(
            envelope = envelopeText,
            expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
            publicKeyBase64 = publicBase64,
            nowMs = fixedNow.toEpochMilli(),
        )

        val expectedIssuedAt = fixedNow.toEpochMilli() - UpdateManifestValidator.DAY_MS
        val expectedExpiresAt = expectedIssuedAt + 120L * UpdateManifestValidator.DAY_MS
        assertEquals(UpdateManifestPublisher.SALAO_PACKAGE_NAME, verified.packageName)
        assertEquals(6, verified.versionCode)
        assertEquals("0.5.0", verified.versionName)
        assertEquals(expectedIssuedAt, verified.issuedAt)
        assertEquals(expectedExpiresAt, verified.expiresAt)
        assertEquals(releaseUrl, verified.downloadUrl)
        assertEquals(sha256Hex(apkBytes), verified.sha256)

        // Confere também a assinatura ASN.1 DER diretamente com a pública X.509.
        val outer = SimpleJson.parseObject(envelopeText)
        assertEquals(setOf("payload", "signature"), outer.keys)
        val payloadBytes = Base64.getDecoder().decode(outer["payload"] as String)
        val signatureBytes = Base64.getDecoder().decode(outer["signature"] as String)
        val pubKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicBase64)))
        val sigOk = Signature.getInstance("SHA256withECDSA").run {
            initVerify(pubKey)
            update(payloadBytes)
            verify(signatureBytes)
        }
        assertTrue(sigOk)

        // Chave privada nunca aparece na saída nem no manifesto.
        val pkBytes = File(dir, UpdateKeyVault.PRIVATE_KEY_FILE).readBytes()
        val loadedPrivate = UpdateKeyVault(dir).loadPrivateKey()
        assertPrivateMaterialAbsent(out.toString(Charsets.UTF_8) + "\n" + envelopeText, pkBytes, loadedPrivate.s.toString(16))
    }

    @Test
    fun cli_atualizacaoManifesto_accepts180DaysAndRejectsOver180Days() {
        val dir = File(tempFolder.root, "cofre-dias")
        val publicBase64 = UpdateKeyVault(dir).create()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val metadata = writeAgpMetadata(File(tempFolder.root, "output-metadata.json"))

        // 180 dias exatos: aceito.
        val okOut = File(tempFolder.root, "ok-180.json")
        val okCode = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", metadata.absolutePath,
                "--url", releaseUrl,
                "--dias", "180",
                "--primeira",
                "--saida", okOut.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(0, okCode)
        val verified = UpdateManifestValidator.verifyEnvelope(
            envelope = Files.readString(okOut.toPath(), Charsets.UTF_8),
            expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
            publicKeyBase64 = publicBase64,
            nowMs = fixedNow.toEpochMilli(),
        )
        assertEquals(180L * UpdateManifestValidator.DAY_MS, verified.expiresAt - verified.issuedAt)

        // > 180 dias, <= 1 dia, sinal, zero à esquerda, espaço ou dígito não ASCII: recusado e não grava arquivo.
        for ((index, badDays) in listOf("181", "365", "1", "0", "-10", "abc", "+7", "07", "007", " 7", "7 ", "７").withIndex()) {
            val badOut = File(tempFolder.root, "bad-$index.json")
            val err = ByteArrayOutputStream()
            val badCode = runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", metadata.absolutePath,
                    "--url", releaseUrl,
                    "--dias", badDays,
                    "--primeira",
                    "--saida", badOut.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(err, true, Charsets.UTF_8),
                clock = { fixedNow },
            )
            assertEquals("esperava recusa para --dias $badDays", 1, badCode)
            assertFalse("não pode criar arquivo para --dias $badDays", badOut.exists())
            assertTrue(err.toString(Charsets.UTF_8).isNotBlank())
        }
    }

    @Test
    fun cli_atualizacaoManifesto_rejectsNonIncreasingVersionAgainstPreviousAndAcceptsHigher() {
        val dir = File(tempFolder.root, "cofre-anterior")
        UpdateKeyVault(dir).create()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val meta6 = writeAgpMetadata(File(tempFolder.root, "meta-6.json"), versionCode = 6, versionName = "0.5.0")
        val manifestV6 = File(tempFolder.root, "manifest.json")

        assertEquals(
            0,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta6.absolutePath,
                    "--url", releaseUrl,
                    "--primeira",
                    "--saida", manifestV6.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                clock = { fixedNow },
            ),
        )
        val originalV6Bytes = manifestV6.readBytes()

        // Mesma versão (6 vs 6): recusada, sem alterar o arquivo.
        val errEqual = ByteArrayOutputStream()
        val codeEqual = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta6.absolutePath,
                "--url", releaseUrl,
                "--anterior", manifestV6.absolutePath,
                "--saida", manifestV6.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errEqual, true, Charsets.UTF_8),
            clock = { fixedNow.plusSeconds(1) },
        )
        assertEquals(1, codeEqual)
        assertTrue(errEqual.toString(Charsets.UTF_8).contains("maior", ignoreCase = true))
        assertArrayEquals(originalV6Bytes, manifestV6.readBytes())

        // Versão menor (5 vs 6): recusada.
        val meta5 = writeAgpMetadata(File(tempFolder.root, "meta-5.json"), versionCode = 5, versionName = "0.4.0")
        val outLower = File(tempFolder.root, "manifest-v5.json")
        val codeLower = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta5.absolutePath,
                "--url", releaseUrl,
                "--anterior", manifestV6.absolutePath,
                "--saida", outLower.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            clock = { fixedNow.plusSeconds(1) },
        )
        assertEquals(1, codeLower)
        assertFalse(outLower.exists())

        // Versão maior (7 vs 6), inclusive gravando sobre o mesmo caminho de --anterior: aceita.
        val meta7 = writeAgpMetadata(File(tempFolder.root, "meta-7.json"), versionCode = 7, versionName = "0.6.0")
        val codeHigher = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta7.absolutePath,
                "--url", releaseUrl,
                "--anterior", manifestV6.absolutePath,
                "--saida", manifestV6.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            clock = { fixedNow.plusSeconds(1) },
        )
        assertEquals(0, codeHigher)
        assertEquals(
            7,
            UpdateManifestValidator.readVersionCodeFromManifest(Files.readString(manifestV6.toPath(), Charsets.UTF_8)),
        )
    }

    @Test
    fun cli_atualizacaoManifesto_rejectsInvalidUrlAndMissingVaultKey() {
        val dir = File(tempFolder.root, "cofre-sem-chave")
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val metadata = writeAgpMetadata(File(tempFolder.root, "output-metadata.json"))
        val output = File(tempFolder.root, "out.json")

        // Sem chave de atualização no cofre.
        val errNoKey = ByteArrayOutputStream()
        assertEquals(
            1,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", metadata.absolutePath,
                    "--url", releaseUrl,
                    "--primeira",
                    "--saida", output.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(errNoKey, true, Charsets.UTF_8),
                clock = { fixedNow },
            ),
        )
        assertTrue(errNoKey.toString(Charsets.UTF_8).contains("chave-atualizacao.pk8"))
        assertFalse(output.exists())

        // Com chave, mas URL insegura (HTTP).
        UpdateKeyVault(dir).create()
        assertEquals(
            1,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", metadata.absolutePath,
                    "--url", "http://github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk",
                    "--primeira",
                    "--saida", output.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                clock = { fixedNow },
            ),
        )
        assertFalse(output.exists())
    }

    @Test
    fun cli_atualizacaoManifesto_validatesExpectedPublicKeyOption() {
        val dir = File(tempFolder.root, "cofre-chave-esperada")
        val publicBase64 = UpdateKeyVault(dir).create()
        val otherPublicBase64 = UpdateKeyVault(File(tempFolder.root, "cofre-outra-chave")).create()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val metadata = writeAgpMetadata(File(tempFolder.root, "output-metadata.json"))

        // Chave igual (com espaço e com =): aceita.
        val okOut1 = File(tempFolder.root, "ok-chave-1.json")
        val okCode1 = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", metadata.absolutePath,
                "--url", releaseUrl,
                "--primeira",
                "--chave-publica", publicBase64,
                "--saida", okOut1.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(0, okCode1)
        assertTrue(okOut1.isFile)

        val okOut2 = File(tempFolder.root, "ok-chave-2.json")
        val okCode2 = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", metadata.absolutePath,
                "--url", releaseUrl,
                "--primeira",
                "--chave-publica=$publicBase64",
                "--saida", okOut2.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(0, okCode2)
        assertTrue(okOut2.isFile)

        // Chave diferente: recusada sem gravar arquivo.
        val badOut = File(tempFolder.root, "bad-chave.json")
        val errDiff = ByteArrayOutputStream()
        val badCode = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", metadata.absolutePath,
                "--url", releaseUrl,
                "--primeira",
                "--chave-publica", otherPublicBase64,
                "--saida", badOut.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errDiff, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(1, badCode)
        assertTrue(errDiff.toString(Charsets.UTF_8).contains("--chave-publica"))
        assertFalse(badOut.exists())
    }

    @Test
    fun cli_atualizacaoManifesto_rejectsMetadataFromAnotherDirectory() {
        val dir = File(tempFolder.root, "cofre-outra-pasta")
        UpdateKeyVault(dir).create()
        val apkDir = File(tempFolder.root, "pasta-apk").apply { mkdirs() }
        val metaDir = File(tempFolder.root, "pasta-meta").apply { mkdirs() }
        val apk = writeFakeApk(File(apkDir, "android-app-release.apk"))
        val metadata = writeAgpMetadata(File(metaDir, "output-metadata.json"), outputFile = "android-app-release.apk")
        val output = File(tempFolder.root, "manifest-outra-pasta.json")

        val err = ByteArrayOutputStream()
        val exitCode = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", metadata.absolutePath,
                "--url", releaseUrl,
                "--primeira",
                "--saida", output.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
            clock = { fixedNow },
        )

        assertEquals(1, exitCode)
        assertTrue(
            "mensagem esperada mencionando mesma pasta, veio: ${err.toString(Charsets.UTF_8)}",
            err.toString(Charsets.UTF_8).contains("mesma pasta", ignoreCase = true),
        )
        assertFalse(output.exists())
    }

    @Test
    fun cli_atualizacaoManifesto_rejectsMetadataWithDifferentApkName() {
        val dir = File(tempFolder.root, "cofre-outro-nome")
        UpdateKeyVault(dir).create()
        val releaseDir = File(tempFolder.root, "release-out").apply { mkdirs() }
        val apk = writeFakeApk(File(releaseDir, "barber-flow-debug.apk"))
        val metadata = writeAgpMetadata(
            File(releaseDir, "output-metadata.json"),
            outputFile = "android-app-release.apk",
        )
        val output = File(tempFolder.root, "manifest-outro-nome.json")

        val err = ByteArrayOutputStream()
        val exitCode = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", metadata.absolutePath,
                "--url", releaseUrl,
                "--primeira",
                "--saida", output.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
            clock = { fixedNow },
        )

        assertEquals(1, exitCode)
        val errText = err.toString(Charsets.UTF_8)
        assertTrue("erro deve citar o nome no metadata, veio: $errText", errText.contains("android-app-release.apk"))
        assertTrue("erro deve citar o nome do APK informado, veio: $errText", errText.contains("barber-flow-debug.apk"))
        assertFalse(output.exists())
    }

    @Test
    fun validator_rejectsTamperedSignatureAndExpiredWindow() {
        val dir = File(tempFolder.root, "cofre-validador")
        val publicBase64 = UpdateKeyVault(dir).create()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val metadata = writeAgpMetadata(File(tempFolder.root, "output-metadata.json"))
        val output = File(tempFolder.root, "manifest.json")

        val published = UpdateManifestPublisher(UpdateKeyVault(dir), clock = { fixedNow }).publish(
            UpdateManifestRequest(
                apkFile = apk,
                metadataFile = metadata,
                downloadUrl = releaseUrl,
                outputFile = output,
                validityDays = 30,
                firstPublication = true,
            ),
        )
        val raw = Files.readString(output.toPath(), Charsets.UTF_8)

        // Expirado no relógio.
        assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.verifyEnvelope(
                envelope = raw,
                expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                publicKeyBase64 = publicBase64,
                nowMs = published.payload.expiresAt,
            )
        }

        // Assinatura adulterada.
        val outer = SimpleJson.parseObject(raw)
        val tampered = """{"payload":${SimpleJson.escapeString(outer["payload"] as String)},"signature":${SimpleJson.escapeString(Base64.getEncoder().encodeToString(ByteArray(70)))}}"""
        assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.verifyEnvelope(
                envelope = tampered,
                expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                publicKeyBase64 = publicBase64,
                nowMs = fixedNow.toEpochMilli(),
            )
        }
    }

    @Test
    fun validator_verifyEnvelopeAcceptsLeadingBomAndRejectsTamperedWithBom() {
        val dir = File(tempFolder.root, "cofre-bom")
        val publicBase64 = UpdateKeyVault(dir).create()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val metadata = writeAgpMetadata(File(tempFolder.root, "output-metadata.json"))
        val output = File(tempFolder.root, "manifest.json")

        val published = UpdateManifestPublisher(UpdateKeyVault(dir), clock = { fixedNow }).publish(
            UpdateManifestRequest(
                apkFile = apk,
                metadataFile = metadata,
                downloadUrl = releaseUrl,
                outputFile = output,
                validityDays = 30,
                firstPublication = true,
            ),
        )
        val raw = Files.readString(output.toPath(), Charsets.UTF_8)
        val verified = UpdateManifestValidator.verifyEnvelope(
            envelope = "\uFEFF$raw",
            expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
            publicKeyBase64 = publicBase64,
            nowMs = fixedNow.toEpochMilli(),
        )
        assertEquals(published.payload, verified)

        val outer = SimpleJson.parseObject(raw)
        val tamperedWithBom = "\uFEFF{\"payload\":${SimpleJson.escapeString(outer["payload"] as String)},\"signature\":${SimpleJson.escapeString(Base64.getEncoder().encodeToString(ByteArray(70)))}}"
        assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.verifyEnvelope(
                envelope = tamperedWithBom,
                expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                publicKeyBase64 = publicBase64,
                nowMs = fixedNow.toEpochMilli(),
            )
        }
    }

    @Test
    fun cli_rejectsFlagAfterPastaAndClienteOnNovaChave() {
        val pastaAsFlagCases = listOf(
            arrayOf("gerar", "--pasta", "--teste", "AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG"),
            arrayOf("nova-chave", "minha-chave", "--pasta", "--teste"),
        )
        for (cmd in pastaAsFlagCases) {
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val exitCode = runCli(
                args = cmd,
                out = PrintStream(out, true, Charsets.UTF_8),
                err = PrintStream(err, true, Charsets.UTF_8),
            )
            assertEquals("esperava recusa para ${cmd.joinToString(" ")}", 1, exitCode)
            assertEquals("", out.toString(Charsets.UTF_8))
            assertTrue(err.toString(Charsets.UTF_8).contains("--pasta"))
            assertFalse("--teste não pode virar pasta", File("--teste").exists())
        }

        val vaultDir = File(tempFolder.root, "cofre-nova-chave-cliente")
        for (clienteArg in listOf(arrayOf("--cliente", "Fulano"), arrayOf("--cliente=Fulano"), arrayOf("--cliente="))) {
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val exitCode = runCli(
                args = arrayOf("nova-chave", "minha-chave", *clienteArg, "--pasta", vaultDir.absolutePath),
                out = PrintStream(out, true, Charsets.UTF_8),
                err = PrintStream(err, true, Charsets.UTF_8),
            )
            assertEquals("esperava recusa para nova-chave ${clienteArg.joinToString(" ")}", 1, exitCode)
            assertEquals("", out.toString(Charsets.UTF_8))
            assertTrue(err.toString(Charsets.UTF_8).contains("--cliente"))
            assertFalse("não deve criar chave quando --cliente é recusado", vaultDir.exists())
        }
    }

    @Test
    fun cli_atualizacaoManifesto_requiresReferenceOrPrimeira_andRejectsCombinations() {
        val dir = File(tempFolder.root, "cofre-primeira")
        UpdateKeyVault(dir).create()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val meta6 = writeAgpMetadata(File(tempFolder.root, "meta-6.json"), versionCode = 6, versionName = "0.5.0")
        val existingOut = File(tempFolder.root, "saida-existente.json").apply {
            writeText("manifesto-intacto", Charsets.UTF_8)
        }
        val originalOutBytes = existingOut.readBytes()

        // Sem --anterior, sem --canal e sem --primeira: recusa dizendo o que passar e não altera --saida.
        val errMissing = ByteArrayOutputStream()
        val codeMissing = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta6.absolutePath,
                "--url", releaseUrl,
                "--saida", existingOut.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errMissing, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(1, codeMissing)
        val missingMsg = errMissing.toString(Charsets.UTF_8)
        assertTrue("erro deve citar --anterior: $missingMsg", missingMsg.contains("--anterior"))
        assertTrue("erro deve citar --canal: $missingMsg", missingMsg.contains("--canal"))
        assertTrue("erro deve citar --primeira: $missingMsg", missingMsg.contains("--primeira"))
        assertArrayEquals(originalOutBytes, existingOut.readBytes())

        // Com --primeira: passa.
        val firstManifest = File(tempFolder.root, "primeiro.json")
        val errFirst = ByteArrayOutputStream()
        val codeFirst = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta6.absolutePath,
                "--url", releaseUrl,
                "--primeira",
                "--saida", firstManifest.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errFirst, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals("erro inesperado com --primeira: ${errFirst.toString(Charsets.UTF_8)}", 0, codeFirst)
        assertTrue(firstManifest.isFile)

        // --primeira junto com --anterior ou --canal (com espaço ou =): recusa sem alterar --saida.
        val badCombos = listOf(
            arrayOf("--primeira", "--anterior", firstManifest.absolutePath),
            arrayOf("--primeira", "--canal", firstManifest.absolutePath),
            arrayOf("--primeira", "--canal=${firstManifest.absolutePath}"),
            arrayOf("--primeira", "--anterior", firstManifest.absolutePath, "--canal", firstManifest.absolutePath),
        )
        for (extra in badCombos) {
            val errCombo = ByteArrayOutputStream()
            val codeCombo = runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta6.absolutePath,
                    "--url", releaseUrl,
                    *extra,
                    "--saida", existingOut.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(errCombo, true, Charsets.UTF_8),
                clock = { fixedNow.plusSeconds(10) },
            )
            assertEquals("esperava recusa para ${extra.joinToString(" ")}", 1, codeCombo)
            assertTrue(errCombo.toString(Charsets.UTF_8).contains("--primeira"))
            assertArrayEquals(originalOutBytes, existingOut.readBytes())
        }

        // --canal sem valor / --canal= vazio recusam; --canal e --primeira recusam em outros comandos.
        val errEmptyCanal = ByteArrayOutputStream()
        assertEquals(
            1,
            runCli(
                args = arrayOf("atualizacao-manifesto", "--canal="),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(errEmptyCanal, true, Charsets.UTF_8),
            ),
        )
        assertTrue(errEmptyCanal.toString(Charsets.UTF_8).contains("--canal="))
        assertEquals(
            1,
            runCli(
                args = arrayOf("atualizacao-chaves", "--primeira", "--pasta", dir.absolutePath),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            ),
        )
        assertEquals(
            1,
            runCli(
                args = arrayOf("gerar", "--canal", firstManifest.absolutePath, "--pasta", dir.absolutePath),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            ),
        )

        // Texto de ajuda menciona --anterior, --canal e --primeira.
        val helpErr = ByteArrayOutputStream()
        assertEquals(
            1,
            runCli(
                args = emptyArray(),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(helpErr, true, Charsets.UTF_8),
            ),
        )
        val helpText = helpErr.toString(Charsets.UTF_8)
        assertTrue(helpText.contains("--anterior"))
        assertTrue(helpText.contains("--canal"))
        assertTrue(helpText.contains("--primeira"))
    }

    @Test
    fun cli_atualizacaoManifesto_anterior_rejectsEqualOrOlderIssuedAtBeforeSigningAndAcceptsNewer() {
        val dir = File(tempFolder.root, "cofre-carimbo-anterior")
        val publicBase64 = UpdateKeyVault(dir).create()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val meta6 = writeAgpMetadata(File(tempFolder.root, "meta-6.json"), versionCode = 6, versionName = "0.5.0")
        val meta7 = writeAgpMetadata(File(tempFolder.root, "meta-7.json"), versionCode = 7, versionName = "0.6.0")
        val manifestFile = File(tempFolder.root, "manifest.json")

        assertEquals(
            0,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta6.absolutePath,
                    "--url", releaseUrl,
                    "--primeira",
                    "--saida", manifestFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                clock = { fixedNow },
            ),
        )
        val originalBytes = manifestFile.readBytes()

        // Carimbo igual (mesmo relógio): recusa, mostra os dois horários e causa provável, e preserva --saida (= --anterior).
        val errEqual = ByteArrayOutputStream()
        val codeEqual = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta7.absolutePath,
                "--url", releaseUrl,
                "--anterior", manifestFile.absolutePath,
                "--saida", manifestFile.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errEqual, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(1, codeEqual)
        val equalMsg = errEqual.toString(Charsets.UTF_8)
        assertTrue("deve mostrar horário legível: $equalMsg", equalMsg.contains("2026-12-15T15:00:00Z"))
        assertTrue("deve mostrar horário em Brasília: $equalMsg", equalMsg.contains("15/12/2026 12:00:00"))
        assertTrue("deve explicar causa provável (relógio): $equalMsg", equalMsg.contains("relógio do computador atrasado", ignoreCase = true))
        assertTrue("deve explicar causa provável (assinado antes): $equalMsg", equalMsg.contains("já foi ao ar", ignoreCase = true))
        assertArrayEquals(originalBytes, manifestFile.readBytes())

        // Carimbo menor (relógio atrasado em 60s): recusa mostrando os dois horários, sem estragar --saida.
        val errOlder = ByteArrayOutputStream()
        val codeOlder = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta7.absolutePath,
                "--url", releaseUrl,
                "--anterior=${manifestFile.absolutePath}",
                "--saida", manifestFile.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errOlder, true, Charsets.UTF_8),
            clock = { fixedNow.minusSeconds(60) },
        )
        assertEquals(1, codeOlder)
        val olderMsg = errOlder.toString(Charsets.UTF_8)
        assertTrue("deve mostrar o horário novo: $olderMsg", olderMsg.contains("2026-12-15T14:59:00Z"))
        assertTrue("deve mostrar o horário do anterior: $olderMsg", olderMsg.contains("2026-12-15T15:00:00Z"))
        assertArrayEquals(originalBytes, manifestFile.readBytes())

        // Carregamento da chave acontece ANTES de comparar issuedAt (autentica a referência antes).
        val emptyVault = File(tempFolder.root, "cofre-vazio-carimbo")
        val errBeforeSign = ByteArrayOutputStream()
        val codeBeforeSign = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta7.absolutePath,
                "--url", releaseUrl,
                "--anterior", manifestFile.absolutePath,
                "--saida", manifestFile.absolutePath,
                "--pasta", emptyVault.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errBeforeSign, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(1, codeBeforeSign)
        val beforeSignMsg = errBeforeSign.toString(Charsets.UTF_8)
        assertTrue("cofre vazio deve falhar ao abrir a chave antes de comparar issuedAt: $beforeSignMsg", beforeSignMsg.contains("chave-atualizacao.pk8"))
        assertFalse("não deve comparar issuedAt sem autenticar a chave do cofre: $beforeSignMsg", beforeSignMsg.contains("issuedAt"))
        assertArrayEquals(originalBytes, manifestFile.readBytes())

        // Com o cofre válido, a recusa de issuedAt ainda acontece ANTES de ler/hashear o APK e assinar.
        val emptyApk = File(tempFolder.root, "android-app-release-vazio.apk").apply {
            writeBytes(ByteArray(0))
        }
        assertTrue(emptyApk.isFile)
        assertEquals(0L, emptyApk.length())
        val meta7Empty = writeAgpMetadata(File(tempFolder.root, "meta-7-vazio.json"), versionCode = 7, versionName = "0.6.0", outputFile = emptyApk.name)
        val errBeforeHash = ByteArrayOutputStream()
        val codeBeforeHash = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", emptyApk.absolutePath,
                "--metadata", meta7Empty.absolutePath,
                "--url", releaseUrl,
                "--anterior", manifestFile.absolutePath,
                "--saida", manifestFile.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errBeforeHash, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(1, codeBeforeHash)
        val beforeHashMsg = errBeforeHash.toString(Charsets.UTF_8)
        assertTrue("recusa deve vir do carimbo antes de ler/hashear o APK: $beforeHashMsg", beforeHashMsg.contains("issuedAt"))
        assertFalse("não deve calcular hash do APK antes de validar issuedAt: $beforeHashMsg", beforeHashMsg.contains("está vazio"))
        assertArrayEquals(originalBytes, manifestFile.readBytes())

        // Carimbo maior (1 ms depois): passa e atualiza o arquivo.
        val newerClock = fixedNow.plusMillis(1)
        val errNewer = ByteArrayOutputStream()
        val codeNewer = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta7.absolutePath,
                "--url", releaseUrl,
                "--anterior", manifestFile.absolutePath,
                "--saida", manifestFile.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errNewer, true, Charsets.UTF_8),
            clock = { newerClock },
        )
        assertEquals("erro inesperado: ${errNewer.toString(Charsets.UTF_8)}", 0, codeNewer)
        val verified = UpdateManifestValidator.verifyEnvelope(
            envelope = Files.readString(manifestFile.toPath(), Charsets.UTF_8),
            expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
            publicKeyBase64 = publicBase64,
            nowMs = newerClock.toEpochMilli(),
        )
        assertEquals(7, verified.versionCode)
        assertEquals(newerClock.toEpochMilli() - UpdateManifestValidator.DAY_MS, verified.issuedAt)
    }

    @Test
    fun cli_atualizacaoManifesto_canal_allowsLowerVersionCodeAndChecksIssuedAtWithBothSyntaxes() {
        val dir = File(tempFolder.root, "cofre-canal")
        val publicBase64 = UpdateKeyVault(dir).create()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val meta6 = writeAgpMetadata(File(tempFolder.root, "meta-6.json"), versionCode = 6, versionName = "0.5.0")
        val meta5 = writeAgpMetadata(File(tempFolder.root, "meta-5.json"), versionCode = 5, versionName = "0.4.9")
        val meta4 = writeAgpMetadata(File(tempFolder.root, "meta-4.json"), versionCode = 4, versionName = "0.4.8")
        val channelFile = File(tempFolder.root, "canal-manifest.json")

        assertEquals(
            0,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta6.absolutePath,
                    "--url", releaseUrl,
                    "--primeira",
                    "--saida", channelFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                clock = { fixedNow },
            ),
        )
        val originalBytes = channelFile.readBytes()

        // Carimbo igual com --canal: recusa e mantém --saida (= --canal) idêntico byte a byte.
        val errEqual = ByteArrayOutputStream()
        assertEquals(
            1,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta5.absolutePath,
                    "--url", releaseUrl,
                    "--canal", channelFile.absolutePath,
                    "--saida", channelFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(errEqual, true, Charsets.UTF_8),
                clock = { fixedNow },
            ),
        )
        assertTrue(errEqual.toString(Charsets.UTF_8).contains("manifesto do canal"))
        assertTrue(errEqual.toString(Charsets.UTF_8).contains("2026-12-15T15:00:00Z"))
        assertArrayEquals(originalBytes, channelFile.readBytes())

        // Carimbo menor com --canal=<arquivo>: recusa e mantém --saida idêntico byte a byte.
        val errOlder = ByteArrayOutputStream()
        assertEquals(
            1,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta5.absolutePath,
                    "--url", releaseUrl,
                    "--canal=${channelFile.absolutePath}",
                    "--saida", channelFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(errOlder, true, Charsets.UTF_8),
                clock = { fixedNow.minusSeconds(30) },
            ),
        )
        val olderMsg = errOlder.toString(Charsets.UTF_8)
        assertTrue(olderMsg.contains("2026-12-15T14:59:30Z"))
        assertTrue(olderMsg.contains("2026-12-15T15:00:00Z"))
        assertArrayEquals(originalBytes, channelFile.readBytes())

        // Retirada: versionCode menor (5 < 6) com carimbo maior usando --canal=<arquivo> passa.
        val t1 = fixedNow.plusSeconds(1)
        val errRollbackEq = ByteArrayOutputStream()
        val codeRollbackEq = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta5.absolutePath,
                "--url", releaseUrl,
                "--canal=${channelFile.absolutePath}",
                "--saida", channelFile.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errRollbackEq, true, Charsets.UTF_8),
            clock = { t1 },
        )
        assertEquals("erro inesperado: ${errRollbackEq.toString(Charsets.UTF_8)}", 0, codeRollbackEq)
        val verifiedV5 = UpdateManifestValidator.verifyEnvelope(
            envelope = Files.readString(channelFile.toPath(), Charsets.UTF_8),
            expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
            publicKeyBase64 = publicBase64,
            nowMs = t1.toEpochMilli(),
        )
        assertEquals(5, verifiedV5.versionCode)
        assertEquals(t1.toEpochMilli() - UpdateManifestValidator.DAY_MS, verifiedV5.issuedAt)

        // Retirada com --canal <arquivo> (separado por espaço) também passa.
        val t2 = fixedNow.plusSeconds(2)
        assertEquals(
            0,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta4.absolutePath,
                    "--url", releaseUrl,
                    "--canal", channelFile.absolutePath,
                    "--saida", channelFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                clock = { t2 },
            ),
        )
        assertEquals(4, UpdateManifestValidator.readVersionCodeFromManifest(Files.readString(channelFile.toPath(), Charsets.UTF_8)))
    }

    @Test
    fun cli_atualizacaoManifesto_anteriorAndCanalTogether_enforcesBothChecks() {
        val dir = File(tempFolder.root, "cofre-ambos")
        UpdateKeyVault(dir).create()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val meta6 = writeAgpMetadata(File(tempFolder.root, "meta-6.json"), versionCode = 6, versionName = "0.5.0")
        val meta7 = writeAgpMetadata(File(tempFolder.root, "meta-7.json"), versionCode = 7, versionName = "0.6.0")
        val meta8 = writeAgpMetadata(File(tempFolder.root, "meta-8.json"), versionCode = 8, versionName = "0.7.0")
        val anteriorFile = File(tempFolder.root, "anterior-v6.json")
        val canalFile = File(tempFolder.root, "canal-v7.json")
        val outFile = File(tempFolder.root, "saida.json").apply { writeText("antes-dos-dois", Charsets.UTF_8) }
        val originalOutBytes = outFile.readBytes()

        // anterior = v6 em T0; canal = v7 em T0 + 10 min.
        assertEquals(
            0,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta6.absolutePath,
                    "--url", releaseUrl,
                    "--primeira",
                    "--saida", anteriorFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                clock = { fixedNow },
            ),
        )
        assertEquals(
            0,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta7.absolutePath,
                    "--url", releaseUrl,
                    "--anterior", anteriorFile.absolutePath,
                    "--saida", canalFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                clock = { fixedNow.plusSeconds(600) },
            ),
        )

        // v8 em T0 + 5 min: passa no --anterior, mas falha no carimbo do --canal -> recusa e preserva --saida.
        val errCanal = ByteArrayOutputStream()
        assertEquals(
            1,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta8.absolutePath,
                    "--url", releaseUrl,
                    "--anterior", anteriorFile.absolutePath,
                    "--canal", canalFile.absolutePath,
                    "--saida", outFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(errCanal, true, Charsets.UTF_8),
                clock = { fixedNow.plusSeconds(300) },
            ),
        )
        assertTrue(errCanal.toString(Charsets.UTF_8).contains("manifesto do canal"))
        assertArrayEquals(originalOutBytes, outFile.readBytes())

        // v6 em T0 + 15 min: passa no carimbo do --canal, mas falha no versionCode do --anterior -> recusa.
        val errAnterior = ByteArrayOutputStream()
        assertEquals(
            1,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta6.absolutePath,
                    "--url", releaseUrl,
                    "--anterior", anteriorFile.absolutePath,
                    "--canal", canalFile.absolutePath,
                    "--saida", outFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(errAnterior, true, Charsets.UTF_8),
                clock = { fixedNow.plusSeconds(900) },
            ),
        )
        assertTrue(errAnterior.toString(Charsets.UTF_8).contains("versão nova", ignoreCase = true))
        assertArrayEquals(originalOutBytes, outFile.readBytes())

        // v8 em T0 + 15 min: passa nas duas conferências.
        assertEquals(
            0,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta8.absolutePath,
                    "--url", releaseUrl,
                    "--anterior", anteriorFile.absolutePath,
                    "--canal", canalFile.absolutePath,
                    "--saida", outFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                clock = { fixedNow.plusSeconds(900) },
            ),
        )
        assertEquals(8, UpdateManifestValidator.readVersionCodeFromManifest(Files.readString(outFile.toPath(), Charsets.UTF_8)))
    }

    @Test
    fun cli_atualizacaoManifesto_rejectsDifferentPackageAndInvalidIssuedAtWithoutTouchingOutput() {
        val dir = File(tempFolder.root, "cofre-invalidos")
        UpdateKeyVault(dir).create()
        val privateKey = UpdateKeyVault(dir).loadPrivateKey()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val meta7 = writeAgpMetadata(File(tempFolder.root, "meta-7.json"), versionCode = 7, versionName = "0.6.0")
        val validOldIssuedAt = fixedNow.minusSeconds(3600).toEpochMilli() - UpdateManifestValidator.DAY_MS

        // Pacote diferente em --canal e em --anterior (assinados com a chave do cofre): recusa e mantém arquivo igual byte a byte.
        val otherPkgManifest = writeRawManifest(
            File(tempFolder.root, "outro-pacote.json"),
            """{"packageName":"com.outro.app","versionCode":6,"issuedAt":$validOldIssuedAt}""",
            privateKey,
        )
        val otherPkgBytes = otherPkgManifest.readBytes()
        for (flag in listOf("--canal", "--anterior")) {
            val errPkg = ByteArrayOutputStream()
            val codePkg = runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta7.absolutePath,
                    "--url", releaseUrl,
                    flag, otherPkgManifest.absolutePath,
                    "--saida", otherPkgManifest.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(errPkg, true, Charsets.UTF_8),
                clock = { fixedNow },
            )
            assertEquals("esperava recusa por pacote diferente com $flag", 1, codePkg)
            assertTrue("erro deve citar outro aplicativo ($flag): ${errPkg.toString(Charsets.UTF_8)}", errPkg.toString(Charsets.UTF_8).contains("com.outro.app"))
            assertArrayEquals(otherPkgBytes, otherPkgManifest.readBytes())
        }

        // issuedAt ausente, não inteiro ou <= 0: recusa tanto em --canal quanto em --anterior, preservando --saida.
        val badPayloads = mapOf(
            "ausente" to """{"packageName":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","versionCode":6}""",
            "string" to """{"packageName":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","versionCode":6,"issuedAt":"$validOldIssuedAt"}""",
            "decimal" to """{"packageName":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","versionCode":6,"issuedAt":1700000000000.5}""",
            "boolean" to """{"packageName":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","versionCode":6,"issuedAt":true}""",
            "null" to """{"packageName":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","versionCode":6,"issuedAt":null}""",
            "zero" to """{"packageName":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","versionCode":6,"issuedAt":0}""",
            "negativo" to """{"packageName":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","versionCode":6,"issuedAt":-1}""",
        )
        for ((caseName, payloadJson) in badPayloads) {
            val badFile = writeRawManifest(File(tempFolder.root, "bad-issuedAt-$caseName.json"), payloadJson, privateKey)
            val badBytes = badFile.readBytes()
            for (flag in listOf("--canal", "--anterior")) {
                val err = ByteArrayOutputStream()
                val code = runCli(
                    args = arrayOf(
                        "atualizacao-manifesto",
                        "--apk", apk.absolutePath,
                        "--metadata", meta7.absolutePath,
                        "--url", releaseUrl,
                        flag, badFile.absolutePath,
                        "--saida", badFile.absolutePath,
                        "--pasta", dir.absolutePath,
                    ),
                    out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                    err = PrintStream(err, true, Charsets.UTF_8),
                    clock = { fixedNow },
                )
                assertEquals("esperava recusa para issuedAt=$caseName com $flag", 1, code)
                assertTrue("stderr vazio para issuedAt=$caseName com $flag", err.toString(Charsets.UTF_8).contains("issuedAt"))
                assertArrayEquals("arquivo modificado na recusa ($caseName / $flag)", badBytes, badFile.readBytes())
            }
        }
    }

    @Test
    fun validator_validateSecureHttpsUriAcceptsCaseInsensitiveHttps() {
        val upper = "HTTPS://github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk"
        val mixed = "HtTpS://github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk"
        assertEquals(upper, UpdateManifestValidator.validateSecureHttpsUri(upper).toString())
        assertEquals(mixed, UpdateManifestValidator.validateSecureHttpsUri(mixed).toString())

        listOf(
            "http://github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk",
            "https://github.com:444/BielWeed/bgod/releases/download/v0.5.0/app.apk",
            "https://user@github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk",
            "https://github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk#frag",
            "https://github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk#",
        ).forEach { bad ->
            assertThrows("esperava recusa para $bad", IllegalArgumentException::class.java) {
                UpdateManifestValidator.validateSecureHttpsUri(bad)
            }
        }
    }

    @Test
    fun validator_blocksLocalPrivateAndReservedHostsAndAcceptsPublicHosts() {
        val blockedUrls = listOf(
            "https://localhost/app.apk",
            "https://LOCALHOST./app.apk",
            "https://sub.localhost/app.apk",
            "https://local/app.apk",
            "https://printer.local/app.apk",
            "https://127.0.0.1/app.apk",
            "https://127.0.0.1:443/app.apk",
            "https://2130706433/app.apk",
            "https://0x7f000001/app.apk",
            "https://0177.0.0.1/app.apk",
            "https://0.0.0.0/app.apk",
            "https://10.0.0.1/app.apk",
            "https://100.64.0.1/app.apk",
            "https://169.254.169.254/app.apk",
            "https://172.16.0.1/app.apk",
            "https://192.0.0.1/app.apk",
            "https://192.168.0.10/app.apk",
            "https://198.18.0.1/app.apk",
            "https://224.0.0.1/app.apk",
            "https://240.0.0.1/app.apk",
            "https://[::1]/app.apk",
            "https://[::]/app.apk",
            "https://[fc00::1]/app.apk",
            "https://[fd00::1]/app.apk",
            "https://[fe80::1]/app.apk",
            "https://[ff02::1]/app.apk",
            "https://[100::1]/app.apk",
            "https://[2002:7f00:1::1]/app.apk",
            "https://[64:ff9b::127.0.0.1]/app.apk",
            "https://[64:ff9b:1::127.0.0.1]/app.apk",
            "https://[::ffff:127.0.0.1]/app.apk",
            "https://[::ffff:7f00:1]/app.apk",
            "https://[::127.0.0.1]/app.apk",
            "https://[::ffff:0:127.0.0.1]/app.apk",
            "https://[fe80::1%25eth0]/app.apk",
        )
        for (bad in blockedUrls) {
            val err = assertThrows("esperava recusa para $bad", IllegalArgumentException::class.java) {
                UpdateManifestValidator.validateSecureHttpsUri(bad)
            }
            assertTrue("mensagem clara esperada para $bad, veio: ${err.message}", err.message!!.contains("rede interna"))
        }

        // Em RFC 2396, java.net.URI("https://127.1/app.apk").host é null: falha fechado como URL inválida.
        val invalidAuthorityUrls = listOf(
            "https://127.1/app.apk",
        )
        for (bad in invalidAuthorityUrls) {
            val err = assertThrows("esperava recusa para $bad", IllegalArgumentException::class.java) {
                UpdateManifestValidator.validateSecureHttpsUri(bad)
            }
            assertTrue("mensagem de URL inválida esperada para $bad, veio: ${err.message}", err.message!!.contains("inválida"))
        }

        val allowedUrls = listOf(
            "https://github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk",
            "https://updates.example.com/app.apk",
            "https://100.63.255.255/app.apk",
            "https://100.128.0.0/app.apk",
            "https://172.15.255.255/app.apk",
            "https://172.32.0.0/app.apk",
            "https://[2606:2800:220:1:248:1893:25c8:1946]/app.apk",
            "https://[::ffff:93.184.216.34]/app.apk",
        )
        for (ok in allowedUrls) {
            assertEquals(ok, UpdateManifestValidator.validateSecureHttpsUri(ok).toString())
        }

        // CLI também recusa host local/privado sem gravar arquivo de saída.
        val dir = File(tempFolder.root, "cofre-host-bloqueado")
        val vault = UpdateKeyVault(dir)
        val publicBase64 = vault.create()
        val privateKey = vault.loadPrivateKey()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val metadata = writeAgpMetadata(File(tempFolder.root, "output-metadata.json"))
        val output = File(tempFolder.root, "manifest-bloqueado.json")
        val err = ByteArrayOutputStream()
        val exitCode = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", metadata.absolutePath,
                "--url", "https://127.0.0.1/app.apk",
                "--primeira",
                "--saida", output.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(1, exitCode)
        assertTrue(err.toString(Charsets.UTF_8).contains("rede interna"))
        assertFalse(output.exists())

        // Envelope assinado com downloadUrl local também é recusado em verifyEnvelope.
        val badPayload = """{"packageName":"com.barberflow.app","versionCode":6,"versionName":"0.5.0","issuedAt":1000,"expiresAt":2000,"downloadUrl":"https://192.168.0.10/app.apk","sha256":"${"a".repeat(64)}"}"""
            .toByteArray(Charsets.UTF_8)
        val badSig = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(badPayload)
            sign()
        }
        val badEnvelope = """{"payload":"${Base64.getEncoder().encodeToString(badPayload)}","signature":"${Base64.getEncoder().encodeToString(badSig)}"}"""
        val badEnvErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.verifyEnvelope(badEnvelope, "com.barberflow.app", publicBase64, 1500L)
        }
        assertTrue("mensagem clara esperada em verifyEnvelope, veio: ${badEnvErr.message}", badEnvErr.message!!.contains("rede interna"))
    }

    @Test
    fun cli_atualizacaoManifesto_validatesReferenceSignaturesAndAcceptsExpiredPrevious() {
        val dir = File(tempFolder.root, "cofre-assinatura-ref")
        val otherDir = File(tempFolder.root, "cofre-outra-ref")
        UpdateKeyVault(dir).create()
        UpdateKeyVault(otherDir).create()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val meta6 = writeAgpMetadata(File(tempFolder.root, "meta-6.json"), versionCode = 6, versionName = "0.5.0")
        val meta7 = writeAgpMetadata(File(tempFolder.root, "meta-7.json"), versionCode = 7, versionName = "0.6.0")
        val expiredPrevious = File(tempFolder.root, "anterior-expirado.json")
        val otherKeyCanal = File(tempFolder.root, "canal-outra-chave.json")
        val outFile = File(tempFolder.root, "saida-ref.json").apply { writeText("intacto", Charsets.UTF_8) }
        val originalOutBytes = outFile.readBytes()

        // Manifesto anterior publicado 130 dias atrás com validade de 120 dias (já expirado em fixedNow).
        assertEquals(
            0,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta6.absolutePath,
                    "--url", releaseUrl,
                    "--dias", "120",
                    "--primeira",
                    "--saida", expiredPrevious.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                clock = { fixedNow.minusSeconds(130L * 86_400L) },
            ),
        )
        // Assinatura legítima mesmo expirada é aceita como --anterior.
        val okOut = File(tempFolder.root, "ok-expirado.json")
        val errOk = ByteArrayOutputStream()
        val codeOk = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta7.absolutePath,
                "--url", releaseUrl,
                "--anterior", expiredPrevious.absolutePath,
                "--saida", okOut.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errOk, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals("erro inesperado com --anterior expirado: ${errOk.toString(Charsets.UTF_8)}", 0, codeOk)
        assertTrue(okOut.isFile)

        // Assinatura adulterada em --anterior: recusada antes de gravar --saida.
        val outer = SimpleJson.parseObject(Files.readString(expiredPrevious.toPath(), Charsets.UTF_8))
        val tamperedPrevious = File(tempFolder.root, "anterior-adulterado.json").apply {
            writeText(
                """{"payload":${SimpleJson.escapeString(outer["payload"] as String)},"signature":${SimpleJson.escapeString(Base64.getEncoder().encodeToString(ByteArray(70) { 2 }))}}""",
                Charsets.UTF_8,
            )
        }
        val errTamperedAnterior = ByteArrayOutputStream()
        assertEquals(
            1,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta7.absolutePath,
                    "--url", releaseUrl,
                    "--anterior", tamperedPrevious.absolutePath,
                    "--saida", outFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(errTamperedAnterior, true, Charsets.UTF_8),
                clock = { fixedNow },
            ),
        )
        assertTrue(errTamperedAnterior.toString(Charsets.UTF_8).contains("Assinatura ECDSA"))
        assertArrayEquals(originalOutBytes, outFile.readBytes())

        // Manifesto --canal assinado por outra chave: recusado sem tocar em --saida.
        assertEquals(
            0,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta6.absolutePath,
                    "--url", releaseUrl,
                    "--primeira",
                    "--saida", otherKeyCanal.absolutePath,
                    "--pasta", otherDir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                clock = { fixedNow.minusSeconds(3600) },
            ),
        )
        val errOtherCanal = ByteArrayOutputStream()
        assertEquals(
            1,
            runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", meta7.absolutePath,
                    "--url", releaseUrl,
                    "--canal", otherKeyCanal.absolutePath,
                    "--saida", outFile.absolutePath,
                    "--pasta", dir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(errOtherCanal, true, Charsets.UTF_8),
                clock = { fixedNow },
            ),
        )
        assertTrue(errOtherCanal.toString(Charsets.UTF_8).contains("Assinatura ECDSA"))
        assertArrayEquals(originalOutBytes, outFile.readBytes())

        // Arquivo acima de MAX_ENVELOPE_BYTES em --anterior ou --canal: recusado antes de ler tudo.
        val oversizedRef = File(tempFolder.root, "ref-gigante.json").apply {
            writeBytes(ByteArray(UpdateManifestValidator.MAX_ENVELOPE_BYTES + 1) { 'x'.code.toByte() })
        }
        for (flag in listOf("--anterior", "--canal")) {
            val errSize = ByteArrayOutputStream()
            assertEquals(
                1,
                runCli(
                    args = arrayOf(
                        "atualizacao-manifesto",
                        "--apk", apk.absolutePath,
                        "--metadata", meta7.absolutePath,
                        "--url", releaseUrl,
                        flag, oversizedRef.absolutePath,
                        "--saida", outFile.absolutePath,
                        "--pasta", dir.absolutePath,
                    ),
                    out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                    err = PrintStream(errSize, true, Charsets.UTF_8),
                    clock = { fixedNow },
                ),
            )
            assertTrue(errSize.toString(Charsets.UTF_8).contains("tamanho máximo"))
            assertArrayEquals(originalOutBytes, outFile.readBytes())
        }
    }

    @Test
    fun publisher_readOutputMetadataAcceptsExactLimitAndRejectsOversizedFile() {
        val dir = File(tempFolder.root, "cofre-metadata-size")
        UpdateKeyVault(dir).create()
        val releaseDir = File(tempFolder.root, "release-metadata-size").apply { mkdirs() }
        val apk = writeFakeApk(File(releaseDir, "android-app-release.apk"))
        val metadata = writeAgpMetadata(File(releaseDir, "output-metadata.json"))
        val baseBytes = metadata.readBytes()
        val publisher = UpdateManifestPublisher(UpdateKeyVault(dir), clock = { fixedNow })

        val exactBytes = baseBytes + ByteArray(UpdateManifestPublisher.MAX_METADATA_BYTES.toInt() - baseBytes.size) { ' '.code.toByte() }
        metadata.writeBytes(exactBytes)
        val parsed = publisher.readOutputMetadata(metadata, apk)
        assertEquals(UpdateManifestPublisher.SALAO_PACKAGE_NAME, parsed.applicationId)
        assertEquals(6, parsed.versionCode)

        metadata.writeBytes(exactBytes + byteArrayOf(' '.code.toByte()))
        val err = assertThrows(IllegalArgumentException::class.java) {
            publisher.readOutputMetadata(metadata, apk)
        }
        assertTrue("erro deve citar tamanho máximo: ${err.message}", err.message!!.contains("tamanho máximo"))
    }

    @Test
    fun publisher_readOutputMetadataRejectsInvalidJsonWithoutLeakingParserDetails() {
        val dir = File(tempFolder.root, "cofre-metadata-json-invalido")
        UpdateKeyVault(dir).create()
        val releaseDir = File(tempFolder.root, "release-metadata-json-invalido").apply { mkdirs() }
        val apk = writeFakeApk(File(releaseDir, "android-app-release.apk"))
        val metadata = File(releaseDir, "output-metadata.json").apply {
            writeText("[]", Charsets.UTF_8)
        }
        val publisher = UpdateManifestPublisher(UpdateKeyVault(dir), clock = { fixedNow })

        val err = assertThrows(IllegalArgumentException::class.java) {
            publisher.readOutputMetadata(metadata, apk)
        }
        assertEquals("Arquivo output-metadata.json inválido.", err.message)
    }

    @Test
    fun validator_rejectsInvalidUtf8InSignedAndReferencePayloads() {
        val dir = File(tempFolder.root, "cofre-utf8-estrito")
        val vault = UpdateKeyVault(dir)
        val publicBase64 = vault.create()
        val privateKey = vault.loadPrivateKey()

        val replacementChar = "\uFFFD"
        val expectedUrl = "https://updates.example.test/app$replacementChar"
        val validControlJson = """{"packageName":"com.barberflow.app","versionCode":2,"versionName":"0.2.0","issuedAt":1000,"expiresAt":2000,"downloadUrl":"$expectedUrl","sha256":"${"a".repeat(64)}"}"""
        val controlBytes = validControlJson.toByteArray(Charsets.UTF_8)
        val controlSig = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(controlBytes)
            sign()
        }
        val controlEnvelope = """{"payload":"${Base64.getEncoder().encodeToString(controlBytes)}","signature":"${Base64.getEncoder().encodeToString(controlSig)}"}"""
        assertEquals(
            expectedUrl,
            UpdateManifestValidator.verifyEnvelope(controlEnvelope, "com.barberflow.app", publicBase64, 1500L).downloadUrl,
        )

        val marker = "__BAD_UTF8__"
        val templateBytes = validControlJson.replace(replacementChar, marker).toByteArray(Charsets.UTF_8)
        val markerBytes = marker.toByteArray(Charsets.UTF_8)
        val idx = (0..(templateBytes.size - markerBytes.size)).firstOrNull { start ->
            markerBytes.indices.all { offset -> templateBytes[start + offset] == markerBytes[offset] }
        } ?: error("marker missing")
        val badBytes = templateBytes.copyOfRange(0, idx) + byteArrayOf(0xFF.toByte()) +
            templateBytes.copyOfRange(idx + markerBytes.size, templateBytes.size)
        val badSig = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(badBytes)
            sign()
        }
        val badEnvelope = """{"payload":"${Base64.getEncoder().encodeToString(badBytes)}","signature":"${Base64.getEncoder().encodeToString(badSig)}"}"""

        val verifyErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.verifyEnvelope(badEnvelope, "com.barberflow.app", publicBase64, 1500L)
        }
        assertTrue("erro esperado de UTF-8 inválido, veio: ${verifyErr.message}", verifyErr.message!!.contains("UTF-8"))

        val prevErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.readVersionCodeFromManifest(badEnvelope, "com.barberflow.app")
        }
        assertTrue("erro esperado de UTF-8 inválido em --anterior, veio: ${prevErr.message}", prevErr.message!!.contains("UTF-8"))

        val canalErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.readIssuedAtFromManifest(badEnvelope, "com.barberflow.app")
        }
        assertTrue("erro esperado de UTF-8 inválido em --canal, veio: ${canalErr.message}", canalErr.message!!.contains("UTF-8"))
    }

    @Test
    fun validator_checksEnvelopeSizeBeforeSingleBomAndRejectsDoubleBomConsistently() {
        val dir = File(tempFolder.root, "cofre-bom-duplo")
        val vault = UpdateKeyVault(dir)
        val publicBase64 = vault.create()
        val publicKey = vault.loadPublicKey()
        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val meta6 = writeAgpMetadata(File(tempFolder.root, "meta-6.json"), versionCode = 6, versionName = "0.5.0")
        val meta7 = writeAgpMetadata(File(tempFolder.root, "meta-7.json"), versionCode = 7, versionName = "0.6.0")
        val manifestFile = File(tempFolder.root, "manifest-bom.json")

        UpdateManifestPublisher(vault, clock = { fixedNow }).publish(
            UpdateManifestRequest(
                apkFile = apk,
                metadataFile = meta6,
                downloadUrl = releaseUrl,
                outputFile = manifestFile,
                firstPublication = true,
            ),
        )
        val raw = Files.readString(manifestFile.toPath(), Charsets.UTF_8)

        // BOM duplo é recusado consistentemente por todos os leitores e pela CLI (--anterior).
        val doubleBom = "\uFEFF\uFEFF$raw"
        assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.readVersionCodeFromManifest(doubleBom, UpdateManifestPublisher.SALAO_PACKAGE_NAME)
        }
        assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.readPreviousManifest(doubleBom, UpdateManifestPublisher.SALAO_PACKAGE_NAME)
        }
        assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.readIssuedAtFromManifest(doubleBom, UpdateManifestPublisher.SALAO_PACKAGE_NAME)
        }
        assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.verifyReferenceSignature(doubleBom, publicKey, "manifesto anterior")
        }
        assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.verifyEnvelope(doubleBom, UpdateManifestPublisher.SALAO_PACKAGE_NAME, publicBase64, fixedNow.toEpochMilli())
        }

        val doubleBomFile = File(tempFolder.root, "anterior-bom-duplo.json").apply {
            writeText(doubleBom, Charsets.UTF_8)
        }
        val outFile = File(tempFolder.root, "saida-bom-duplo.json")
        val exitCode = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", meta7.absolutePath,
                "--url", releaseUrl,
                "--anterior", doubleBomFile.absolutePath,
                "--saida", outFile.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            clock = { fixedNow.plusSeconds(1) },
        )
        assertEquals(1, exitCode)
        assertFalse(outFile.exists())

        // BOM único no teto exato (MAX_ENVELOPE_BYTES incluindo os 3 bytes do BOM): aceito.
        val rawByteLen = raw.toByteArray(Charsets.UTF_8).size
        val exactWithBom = "\uFEFF" + raw + " ".repeat(UpdateManifestValidator.MAX_ENVELOPE_BYTES - rawByteLen - 3)
        assertEquals(UpdateManifestValidator.MAX_ENVELOPE_BYTES, exactWithBom.toByteArray(Charsets.UTF_8).size)
        assertEquals(6, UpdateManifestValidator.readVersionCodeFromManifest(exactWithBom, UpdateManifestPublisher.SALAO_PACKAGE_NAME))
        UpdateManifestValidator.verifyReferenceSignature(exactWithBom, publicKey, "manifesto anterior")
        assertEquals(
            6,
            UpdateManifestValidator.verifyEnvelope(exactWithBom, UpdateManifestPublisher.SALAO_PACKAGE_NAME, publicBase64, fixedNow.toEpochMilli()).versionCode,
        )

        // BOM único com 1 byte acima do teto (corpo sem BOM ainda cabe no limite): recusado antes de remover o BOM.
        val overByOneWithBom = exactWithBom + " "
        assertEquals(UpdateManifestValidator.MAX_ENVELOPE_BYTES + 1, overByOneWithBom.toByteArray(Charsets.UTF_8).size)
        assertTrue(overByOneWithBom.removePrefix("\uFEFF").toByteArray(Charsets.UTF_8).size <= UpdateManifestValidator.MAX_ENVELOPE_BYTES)
        val prevErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.readPreviousManifest(overByOneWithBom, UpdateManifestPublisher.SALAO_PACKAGE_NAME)
        }
        val canalErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.readIssuedAtFromManifest(overByOneWithBom, UpdateManifestPublisher.SALAO_PACKAGE_NAME)
        }
        val sigErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.verifyReferenceSignature(overByOneWithBom, publicKey, "manifesto anterior")
        }
        val envErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.verifyEnvelope(overByOneWithBom, UpdateManifestPublisher.SALAO_PACKAGE_NAME, publicBase64, fixedNow.toEpochMilli())
        }
        assertTrue(prevErr.message!!.contains("tamanho máximo"))
        assertTrue(canalErr.message!!.contains("tamanho máximo"))
        assertTrue(sigErr.message!!.contains("tamanho máximo"))
        assertTrue(envErr.message!!.contains("excede o limite"))
    }

    @Test
    fun publisher_moveManifestAtomicallyUsesAtomicMoveAndFallsBackOnlyOnUnsupported() {
        val dir = tempFolder.newFolder("atomic-move")
        val source = File(dir, "manifest.tmp").toPath()
        val target = File(dir, "manifest.json").toPath()

        // 1) Caminho feliz: uma única chamada com REPLACE_EXISTING + ATOMIC_MOVE.
        val happyOptions = mutableListOf<List<StandardCopyOption>>()
        moveManifestAtomically(source, target) { _, _, opts ->
            happyOptions.add(opts.toList())
        }
        assertEquals(1, happyOptions.size)
        assertEquals(
            setOf(StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE),
            happyOptions.single().toSet(),
        )

        // 2) Fallback apenas em AtomicMoveNotSupportedException: segunda chamada só com REPLACE_EXISTING.
        val fallbackOptions = mutableListOf<List<StandardCopyOption>>()
        moveManifestAtomically(source, target) { _, _, opts ->
            fallbackOptions.add(opts.toList())
            if (fallbackOptions.size == 1) {
                throw AtomicMoveNotSupportedException(source.toString(), target.toString(), "unsupported")
            }
        }
        assertEquals(2, fallbackOptions.size)
        assertEquals(
            setOf(StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE),
            fallbackOptions[0].toSet(),
        )
        assertEquals(listOf(StandardCopyOption.REPLACE_EXISTING), fallbackOptions[1])

        // 3) Outra IOException propaga imediatamente sem segunda tentativa.
        var attempts = 0
        assertThrows(IOException::class.java) {
            moveManifestAtomically(source, target) { _, _, _ ->
                attempts += 1
                throw IOException("disk error")
            }
        }
        assertEquals(1, attempts)
    }

    @Test
    fun validatorAndPublisher_rejectIssuedAtZeroAndClockAtDayMs() {
        val dir = File(tempFolder.root, "cofre-issued-at-zero")
        val vault = UpdateKeyVault(dir)
        val publicBase64 = vault.create()
        val privateKey = vault.loadPrivateKey()

        fun sign(issuedAt: Long): String {
            val payload = """{"packageName":"com.barberflow.app","versionCode":6,"versionName":"0.5.0","issuedAt":$issuedAt,"expiresAt":2000,"downloadUrl":"https://updates.example.com/app.apk","sha256":"${"a".repeat(64)}"}"""
                .toByteArray(Charsets.UTF_8)
            val sig = Signature.getInstance("SHA256withECDSA").run {
                initSign(privateKey)
                update(payload)
                sign()
            }
            return """{"payload":"${Base64.getEncoder().encodeToString(payload)}","signature":"${Base64.getEncoder().encodeToString(sig)}"}"""
        }

        val zeroErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.verifyEnvelope(sign(0L), "com.barberflow.app", publicBase64, 1_000L)
        }
        assertTrue(zeroErr.message!!.contains("Janela de validade"))
        assertEquals(
            1L,
            UpdateManifestValidator.verifyEnvelope(sign(1L), "com.barberflow.app", publicBase64, 1_000L).issuedAt,
        )

        val apk = writeFakeApk(File(tempFolder.root, "android-app-release.apk"))
        val meta = writeAgpMetadata(File(tempFolder.root, "output-metadata.json"), versionCode = 6, versionName = "0.5.0")
        val outFile = File(tempFolder.root, "manifest-epoch.json")
        val boundaryClockErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestPublisher(vault, clock = { Instant.ofEpochMilli(UpdateManifestValidator.DAY_MS) }).publish(
                UpdateManifestRequest(
                    apkFile = apk,
                    metadataFile = meta,
                    downloadUrl = releaseUrl,
                    outputFile = outFile,
                    validityDays = 2,
                    firstPublication = true,
                ),
            )
        }
        assertTrue(boundaryClockErr.message!!.contains("Relógio do sistema inválido"))
        assertFalse(outFile.exists())

        val published = UpdateManifestPublisher(
            vault,
            clock = { Instant.ofEpochMilli(UpdateManifestValidator.DAY_MS + 1L) },
        ).publish(
            UpdateManifestRequest(
                apkFile = apk,
                metadataFile = meta,
                downloadUrl = releaseUrl,
                outputFile = outFile,
                validityDays = 2,
                firstPublication = true,
            ),
        )
        assertEquals(1L, published.payload.issuedAt)
        assertTrue(outFile.isFile)
    }

    @Test
    fun cli_atualizacaoManifesto_verifiesReferenceSignatureBeforeVersionIssuedAtAndApkHash() {
        val dir = File(tempFolder.root, "cofre-sig-antes")
        UpdateKeyVault(dir).create()
        val emptyApk = File(tempFolder.root, "android-app-release.apk").apply {
            writeBytes(ByteArray(0))
        }
        assertTrue(emptyApk.isFile)
        assertEquals(0L, emptyApk.length())
        val meta7 = writeAgpMetadata(File(tempFolder.root, "meta-sig-antes.json"), versionCode = 7, versionName = "0.6.0")
        val futureIssuedAt = fixedNow.plusSeconds(86_400).toEpochMilli()
        val forgedPrevious = File(tempFolder.root, "anterior-v999-invalido.json").apply {
            val payloadB64 = Base64.getEncoder().encodeToString(
                """{"packageName":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","versionCode":999,"issuedAt":$futureIssuedAt}"""
                    .toByteArray(Charsets.UTF_8),
            )
            val sigB64 = Base64.getEncoder().encodeToString(ByteArray(70) { 1 })
            writeText("""{"payload":"$payloadB64","signature":"$sigB64"}""", Charsets.UTF_8)
        }
        val outFile = File(tempFolder.root, "saida-sig-antes.json")

        val errPrev = ByteArrayOutputStream()
        val codePrev = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", emptyApk.absolutePath,
                "--metadata", meta7.absolutePath,
                "--url", releaseUrl,
                "--anterior", forgedPrevious.absolutePath,
                "--saida", outFile.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errPrev, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        val prevMsg = errPrev.toString(Charsets.UTF_8)
        assertEquals(1, codePrev)
        assertTrue("erro deve citar Assinatura ECDSA do manifesto anterior: $prevMsg", prevMsg.contains("Assinatura ECDSA do manifesto anterior"))
        assertFalse("não deve comparar versionCode antes da assinatura: $prevMsg", prevMsg.contains("999"))
        assertFalse("não deve comparar versionCode antes da assinatura: $prevMsg", prevMsg.contains("precisa ser maior"))
        assertFalse("não deve calcular hash do APK antes da assinatura: $prevMsg", prevMsg.contains("está vazio"))
        assertFalse(outFile.exists())

        val errCanal = ByteArrayOutputStream()
        val codeCanal = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", emptyApk.absolutePath,
                "--metadata", meta7.absolutePath,
                "--url", releaseUrl,
                "--canal", forgedPrevious.absolutePath,
                "--saida", outFile.absolutePath,
                "--pasta", dir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(errCanal, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        val canalMsg = errCanal.toString(Charsets.UTF_8)
        assertEquals(1, codeCanal)
        assertTrue("erro deve citar Assinatura ECDSA do manifesto do canal: $canalMsg", canalMsg.contains("Assinatura ECDSA do manifesto do canal"))
        assertFalse("não deve comparar issuedAt antes da assinatura: $canalMsg", canalMsg.contains("issuedAt"))
        assertFalse("não deve calcular hash do APK antes da assinatura: $canalMsg", canalMsg.contains("está vazio"))
        assertFalse(outFile.exists())
    }

    private fun writeRawManifest(file: File, payloadJson: String, privateKey: ECPrivateKey): File {
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
        val payloadB64 = Base64.getEncoder().encodeToString(payloadBytes)
        val sigBytes = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(payloadBytes)
            sign()
        }
        val sigB64 = Base64.getEncoder().encodeToString(sigBytes)
        file.writeText("""{"payload":"$payloadB64","signature":"$sigB64"}""", Charsets.UTF_8)
        return file
    }

    private fun assertPrivateMaterialAbsent(output: String, pkBytes: ByteArray, scalarHex: String) {
        assertFalse(output.contains(Base64.getEncoder().encodeToString(pkBytes)))
        assertFalse(output.contains(Base64.getUrlEncoder().withoutPadding().encodeToString(pkBytes)))
        assertFalse(output.contains(pkBytes.joinToString("") { "%02x".format(it) }, ignoreCase = true))
        assertFalse(output.contains(scalarHex, ignoreCase = true))
        assertFalse(output.contains(String(pkBytes, Charsets.ISO_8859_1)))
    }
}
