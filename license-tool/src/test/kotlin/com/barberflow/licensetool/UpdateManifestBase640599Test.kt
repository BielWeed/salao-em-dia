package com.barberflow.licensetool

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateManifestBase640599Test {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val fixedNow: Instant = Instant.parse("2026-12-27T16:00:00Z")
    private val releaseUrl = "https://updates.example.test/salao-0.5.99.apk"
    private val invalidBase64Samples = listOf(
        "***invalido***",
        "AAAA ",
        "AA_A",
        "A",
        "AA==A",
    )

    private fun validPayloadBase64(): String {
        val json =
            """{"packageName":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","versionCode":6,"versionName":"0.5.99","issuedAt":1000,"expiresAt":2000,"downloadUrl":"$releaseUrl","sha256":"${"a".repeat(64)}"}"""
        return Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    private fun envelope(payload: String, signature: String): String =
        """{"payload":${SimpleJson.escapeString(payload)},"signature":${SimpleJson.escapeString(signature)}}"""

    private fun assertInvalidBase64Message(
        err: IllegalArgumentException,
        expectedField: String,
        expectedLabel: String,
    ) {
        assertEquals("Campo '$expectedField' em Base64 inválido no $expectedLabel.", err.message)
        assertFalse("não deve vazar inglês do JDK: ${err.message}", err.message!!.contains("Illegal base64", ignoreCase = true))
        assertNull("não deve expor causa crua do JDK", err.cause)
    }

    @Test
    fun verifyEnvelope_rejectsInvalidBase64InPayloadAndSignatureWithoutLeakingEnglish() {
        val vaultDir = File(tempFolder.root, "cofre-base64-envelope")
        val publicBase64 = UpdateKeyVault(vaultDir).create()
        val validPayload = validPayloadBase64()
        val validSig = Base64.getEncoder().encodeToString(ByteArray(70) { 1 })

        for (bad in invalidBase64Samples) {
            val payloadErr = assertThrows(IllegalArgumentException::class.java) {
                UpdateManifestValidator.verifyEnvelope(
                    envelope = envelope(payload = bad, signature = validSig),
                    expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                    publicKeyBase64 = publicBase64,
                    nowMs = 1500L,
                )
            }
            assertInvalidBase64Message(payloadErr, "payload", "manifesto")

            val sigErr = assertThrows(IllegalArgumentException::class.java) {
                UpdateManifestValidator.verifyEnvelope(
                    envelope = envelope(payload = validPayload, signature = bad),
                    expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                    publicKeyBase64 = publicBase64,
                    nowMs = 1500L,
                )
            }
            assertInvalidBase64Message(sigErr, "signature", "manifesto")
        }

        // Controle: Base64 válido com assinatura incorreta continua caindo na checagem ECDSA.
        val sigMismatch = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestValidator.verifyEnvelope(
                envelope = envelope(payload = validPayload, signature = validSig),
                expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                publicKeyBase64 = publicBase64,
                nowMs = 1500L,
            )
        }
        assertTrue(sigMismatch.message!!.contains("Assinatura ECDSA"))
    }

    @Test
    fun verifyReferenceSignature_rejectsInvalidBase64InPayloadAndSignatureWithoutLeakingEnglish() {
        val vaultDir = File(tempFolder.root, "cofre-base64-ref")
        val vault = UpdateKeyVault(vaultDir).apply { create() }
        val publicKey = vault.loadPublicKey()
        val validPayload = validPayloadBase64()
        val validSig = Base64.getEncoder().encodeToString(ByteArray(70) { 1 })

        for (label in listOf("manifesto anterior", "manifesto do canal")) {
            for (bad in invalidBase64Samples) {
                val payloadErr = assertThrows(IllegalArgumentException::class.java) {
                    UpdateManifestValidator.verifyReferenceSignature(
                        envelope = envelope(payload = bad, signature = validSig),
                        publicKey = publicKey,
                        titleLabel = label,
                    )
                }
                assertInvalidBase64Message(payloadErr, "payload", label)

                val sigErr = assertThrows(IllegalArgumentException::class.java) {
                    UpdateManifestValidator.verifyReferenceSignature(
                        envelope = envelope(payload = validPayload, signature = bad),
                        publicKey = publicKey,
                        titleLabel = label,
                    )
                }
                assertInvalidBase64Message(sigErr, "signature", label)
            }
        }
    }

    @Test
    fun referenceReadersAndCli_rejectInvalidBase64WithoutLeakingEnglishOrTouchingOutput() {
        val validSig = Base64.getEncoder().encodeToString(ByteArray(70) { 1 })
        for (bad in invalidBase64Samples) {
            val badEnvelope = envelope(payload = bad, signature = validSig)

            val versionErr = assertThrows(IllegalArgumentException::class.java) {
                UpdateManifestValidator.readVersionCodeFromManifest(
                    badEnvelope,
                    UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                )
            }
            assertInvalidBase64Message(versionErr, "payload", "manifesto anterior")

            val previousErr = assertThrows(IllegalArgumentException::class.java) {
                UpdateManifestValidator.readPreviousManifest(
                    badEnvelope,
                    UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                )
            }
            assertInvalidBase64Message(previousErr, "payload", "manifesto anterior")

            val canalErr = assertThrows(IllegalArgumentException::class.java) {
                UpdateManifestValidator.readIssuedAtFromManifest(
                    badEnvelope,
                    UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                )
            }
            assertInvalidBase64Message(canalErr, "payload", "manifesto do canal")
        }

        val vaultDir = File(tempFolder.root, "cofre-base64-cli")
        UpdateKeyVault(vaultDir).create()
        val releaseDir = File(tempFolder.root, "release-base64-cli").apply { mkdirs() }
        val apk = File(releaseDir, "android-app-release.apk").apply {
            writeBytes("fake-apk-0599".toByteArray(Charsets.UTF_8))
        }
        val metadata = File(releaseDir, "output-metadata.json").apply {
            writeText(
                """{"applicationId":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","elements":[{"outputFile":"android-app-release.apk","versionCode":7,"versionName":"0.5.99"}]}""",
                Charsets.UTF_8,
            )
        }
        val badRef = File(releaseDir, "bad-ref.json").apply {
            writeText(envelope(payload = "***invalido***", signature = validSig), Charsets.UTF_8)
        }
        val outManifest = File(releaseDir, "manifest-out.json").apply {
            writeText("intacto", Charsets.UTF_8)
        }
        val originalOutBytes = outManifest.readBytes()

        for ((flag, expectedLabel) in listOf("--anterior" to "manifesto anterior", "--canal" to "manifesto do canal")) {
            val err = ByteArrayOutputStream()
            val exitCode = runCli(
                args = arrayOf(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", metadata.absolutePath,
                    "--url", releaseUrl,
                    flag, badRef.absolutePath,
                    "--saida", outManifest.absolutePath,
                    "--pasta", vaultDir.absolutePath,
                ),
                out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
                err = PrintStream(err, true, Charsets.UTF_8),
                clock = { fixedNow },
            )
            assertEquals(1, exitCode)
            val stderr = err.toString(Charsets.UTF_8)
            assertTrue("stderr inesperado ($flag): $stderr", stderr.contains("Campo 'payload' em Base64 inválido no $expectedLabel."))
            assertFalse("não deve vazar inglês ($flag): $stderr", stderr.contains("Illegal base64", ignoreCase = true))
            assertArrayEquals(originalOutBytes, outManifest.readBytes())
        }
    }

    @Test
    fun bat_rechecksJavaHomeAfterStrippingQuotesAndPassesClienteWithEquals() {
        val text = String(locateBat().readBytes(), Charsets.US_ASCII)
        val lines = text.lines()
        val stripLine = "set \"JAVA_HOME=%JAVA_HOME:\"=%\""
        val stripIdx = lines.indexOfFirst { it.trim() == stripLine }
        assertTrue("deve conter limpeza de aspas em JAVA_HOME", stripIdx >= 0)
        assertEquals(
            "if not defined JAVA_HOME goto :java_jbr",
            lines[stripIdx + 1].trim(),
        )
        assertEquals(
            "as 3 chamadas com cliente devem usar --cliente=\"%CLIENTE%\"",
            3,
            lines.count { it.contains("--cliente=\"%CLIENTE%\"") },
        )
        assertEquals(
            "nenhuma chamada deve usar --cliente \"%CLIENTE%\"",
            0,
            lines.count { it.contains("--cliente \"%CLIENTE%\"") },
        )
    }

    @Test
    fun bat_emptyQuotedJavaHomeFallsBackToJbrWithoutProbingRootBinOnWindows() {
        Assume.assumeTrue("teste cmd.exe só roda no Windows", System.getProperty("os.name").startsWith("Windows"))
        val batLines = String(locateBat().readBytes(), Charsets.US_ASCII).lines()
        val start = batLines.indexOfFirst { it.trim() == "set \"JAVA_EXE=\"" }
        val end = batLines.indexOfFirst { it.trim() == ":java_ok" }
        assertTrue("bloco de detecção do Java não encontrado no .bat", start in 0 until end)
        val block = batLines.subList(start, end)

        val sandbox = File(tempFolder.root, "java-home-probe").apply { mkdirs() }
        val fakeJbr = File(sandbox, "fake-jbr")
        val fakeJava = File(fakeJbr, "bin\\java.exe").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(0))
        }
        val probeBat = File(sandbox, "probe.bat")
        val script = buildList {
            add("setlocal EnableExtensions DisableDelayedExpansion")
            add("set \"JBR_HOME=${fakeJbr.absolutePath}\"")
            addAll(block)
            add("echo UNREACHABLE")
            add("exit /b 9")
            add(":java_ok")
            add("echo RESULT_JAVA_HOME=%JAVA_HOME%")
            add("echo RESULT_JAVA_EXE=%JAVA_EXE%")
            add("exit /b 0")
        }.joinToString("\r\n", postfix = "\r\n")
        Files.write(probeBat.toPath(), script.toByteArray(Charsets.US_ASCII))

        val systemRoot = System.getenv("SystemRoot") ?: "C:\\Windows"
        for (rawJavaHome in listOf("\"\"", "\"\"\"\"")) {
            val builder = ProcessBuilder("cmd.exe", "/c", probeBat.absolutePath)
                .directory(sandbox)
                .redirectErrorStream(true)
            builder.environment().apply {
                put("SystemRoot", systemRoot)
                put("PATH", "$systemRoot\\System32")
                put("JAVA_HOME", rawJavaHome)
            }
            val process = builder.start()
            val output = StringBuffer()
            val reader = Thread {
                val input = process.inputStream
                while (true) {
                    val b = input.read()
                    if (b < 0) break
                    output.append(b.toChar())
                }
            }.apply { isDaemon = true; start() }
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                reader.join(5_000)
                error("probe JAVA_HOME=$rawJavaHome travou")
            }
            reader.join(5_000)
            val text = output.toString()
            assertEquals("JAVA_HOME=$rawJavaHome: $text", 0, process.exitValue())
            assertFalse(
                "não deve consultar \\bin\\java.exe após remover aspas de $rawJavaHome: $text",
                text.contains("if exist \"\\bin\\java.exe\""),
            )
            assertTrue("deve cair em JBR_HOME ($rawJavaHome): $text", text.contains("RESULT_JAVA_HOME=${fakeJbr.absolutePath}"))
            assertTrue("deve resolver JAVA_EXE no JBR_HOME ($rawJavaHome): $text", text.contains("RESULT_JAVA_EXE=${fakeJava.absolutePath}"))
        }
    }

    @Test(timeout = 30_000)
    fun canonicalBase64_acceptedForValidManifestAndRejectedOnTrailingBitsUnpaddedOrWhitespace() {
        val vaultDir = File(tempFolder.root, "cofre-base64-canonical")
        val vault = UpdateKeyVault(vaultDir)
        val publicBase64 = vault.create()
        val privateKey = vault.loadPrivateKey()
        val publicKey = vault.loadPublicKey(privateKey)

        assertTrue(publicBase64.endsWith("=="))
        assertArrayEquals(publicKey.encoded, UpdateManifestValidator.parsePublicKey(publicBase64).encoded)

        val unpaddedPub = publicBase64.trimEnd('=')
        assertArrayEquals(publicKey.encoded, Base64.getDecoder().decode(unpaddedPub))
        val badPublicKeys = listOf(
            malleateBase64TrailingBits(publicBase64),
            unpaddedPub,
            " $publicBase64",
            "$publicBase64 ",
            "${publicBase64.take(8)} ${publicBase64.drop(8)}",
            "${publicBase64.take(8)}\n${publicBase64.drop(8)}",
            "${publicBase64.take(8)}\r\n${publicBase64.drop(8)}",
            "${publicBase64.dropLast(1)}A",
            "$publicBase64=",
        )
        for (badPub in badPublicKeys) {
            val parseErr = assertThrows(IllegalArgumentException::class.java) {
                UpdateManifestValidator.parsePublicKey(badPub)
            }
            assertTrue(
                "esperava erro de chave pública inválida, veio: ${parseErr.message}",
                parseErr.message!!.contains("Chave pública de atualização inválida"),
            )
        }

        val basePayloadJson =
            """{"packageName":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","versionCode":6,"versionName":"0.5.99","issuedAt":1000,"expiresAt":2000,"downloadUrl":"$releaseUrl","sha256":"${"a".repeat(64)}"}"""

        for ((rem, expectedPadding) in listOf(1 to "==", 2 to "=")) {
            val payloadBytes = jsonBytesWithRemainder(basePayloadJson, rem)
            val payloadB64 = Base64.getEncoder().encodeToString(payloadBytes)
            assertTrue(payloadB64.endsWith(expectedPadding))
            val sigB64 = signWithPadding(privateKey, payloadBytes, expectedPadding)
            val validEnvelope = envelope(payload = payloadB64, signature = sigB64)

            val verified = UpdateManifestValidator.verifyEnvelope(
                envelope = validEnvelope,
                expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                publicKeyBase64 = publicBase64,
                nowMs = 1500L,
            )
            assertEquals(6, verified.versionCode)
            UpdateManifestValidator.verifyReferenceSignature(validEnvelope, publicKey, "manifesto anterior")

            for (badPub in badPublicKeys) {
                assertThrows(IllegalArgumentException::class.java) {
                    UpdateManifestValidator.verifyEnvelope(
                        envelope = validEnvelope,
                        expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                        publicKeyBase64 = badPub,
                        nowMs = 1500L,
                    )
                }
            }

            val unpaddedPayload = payloadB64.trimEnd('=')
            assertArrayEquals(payloadBytes, Base64.getDecoder().decode(unpaddedPayload))
            val badPayloads = listOf(
                malleateBase64TrailingBits(payloadB64),
                unpaddedPayload,
                " $payloadB64",
                "$payloadB64 ",
                "${payloadB64.take(8)} ${payloadB64.drop(8)}",
                "${payloadB64.take(8)}\n${payloadB64.drop(8)}",
                "${payloadB64.take(8)}\r\n${payloadB64.drop(8)}",
                "$payloadB64=",
            )
            for (badPayload in badPayloads) {
                val badEnvelope = envelope(payload = badPayload, signature = sigB64)
                val envErr = assertThrows(IllegalArgumentException::class.java) {
                    UpdateManifestValidator.verifyEnvelope(
                        envelope = badEnvelope,
                        expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                        publicKeyBase64 = publicBase64,
                        nowMs = 1500L,
                    )
                }
                assertInvalidBase64Message(envErr, "payload", "manifesto")

                val refErr = assertThrows(IllegalArgumentException::class.java) {
                    UpdateManifestValidator.verifyReferenceSignature(badEnvelope, publicKey, "manifesto anterior")
                }
                assertInvalidBase64Message(refErr, "payload", "manifesto anterior")

                val verErr = assertThrows(IllegalArgumentException::class.java) {
                    UpdateManifestValidator.readVersionCodeFromManifest(badEnvelope, UpdateManifestPublisher.SALAO_PACKAGE_NAME)
                }
                assertInvalidBase64Message(verErr, "payload", "manifesto anterior")

                val prevErr = assertThrows(IllegalArgumentException::class.java) {
                    UpdateManifestValidator.readPreviousManifest(badEnvelope, UpdateManifestPublisher.SALAO_PACKAGE_NAME)
                }
                assertInvalidBase64Message(prevErr, "payload", "manifesto anterior")

                val canalErr = assertThrows(IllegalArgumentException::class.java) {
                    UpdateManifestValidator.readIssuedAtFromManifest(badEnvelope, UpdateManifestPublisher.SALAO_PACKAGE_NAME)
                }
                assertInvalidBase64Message(canalErr, "payload", "manifesto do canal")
            }

            val unpaddedSig = sigB64.trimEnd('=')
            assertArrayEquals(Base64.getDecoder().decode(sigB64), Base64.getDecoder().decode(unpaddedSig))
            val badSigs = listOf(
                malleateBase64TrailingBits(sigB64),
                unpaddedSig,
                " $sigB64",
                "$sigB64 ",
                "${sigB64.take(8)} ${sigB64.drop(8)}",
                "${sigB64.take(8)}\n${sigB64.drop(8)}",
                "${sigB64.take(8)}\r\n${sigB64.drop(8)}",
                "$sigB64=",
            )
            for (badSig in badSigs) {
                val badEnvelope = envelope(payload = payloadB64, signature = badSig)
                val envErr = assertThrows(IllegalArgumentException::class.java) {
                    UpdateManifestValidator.verifyEnvelope(
                        envelope = badEnvelope,
                        expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                        publicKeyBase64 = publicBase64,
                        nowMs = 1500L,
                    )
                }
                assertInvalidBase64Message(envErr, "signature", "manifesto")

                val refErr = assertThrows(IllegalArgumentException::class.java) {
                    UpdateManifestValidator.verifyReferenceSignature(badEnvelope, publicKey, "manifesto anterior")
                }
                assertInvalidBase64Message(refErr, "signature", "manifesto anterior")
            }
        }
    }

    @Test(timeout = 30_000)
    fun publisher_rejectsNonCanonicalBase64InPreviousManifestAndExpectedPublicKeyWithoutWritingOutput() {
        val vaultDir = File(tempFolder.root, "cofre-publish-canonical")
        val vault = UpdateKeyVault(vaultDir)
        val publicBase64 = vault.create()
        val privateKey = vault.loadPrivateKey()

        val releaseDir = File(tempFolder.root, "release-publish-canonical").apply { mkdirs() }
        val apk = File(releaseDir, "android-app-release.apk").apply {
            writeBytes("fake-apk-05102".toByteArray(Charsets.UTF_8))
        }
        val metadata = File(releaseDir, "output-metadata.json").apply {
            writeText(
                """{"applicationId":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","elements":[{"outputFile":"android-app-release.apk","versionCode":7,"versionName":"0.5.102"}]}""",
                Charsets.UTF_8,
            )
        }

        val prevIssuedAt = fixedNow.toEpochMilli() - UpdateManifestValidator.DAY_MS
        val prevExpiresAt = prevIssuedAt + 120L * UpdateManifestValidator.DAY_MS
        val prevJson =
            """{"packageName":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","versionCode":6,"versionName":"0.5.101","issuedAt":$prevIssuedAt,"expiresAt":$prevExpiresAt,"downloadUrl":"$releaseUrl","sha256":"${"a".repeat(64)}"}"""
        val prevPayloadBytes = jsonBytesWithRemainder(prevJson, 1)
        val prevPayloadB64 = Base64.getEncoder().encodeToString(prevPayloadBytes)
        val prevSigB64 = signWithPadding(privateKey, prevPayloadBytes, "==")

        val canonicalPrevFile = File(releaseDir, "prev-canonical.json").apply {
            writeText(envelope(payload = prevPayloadB64, signature = prevSigB64), Charsets.UTF_8)
        }
        val publisher = UpdateManifestPublisher(vault, clock = { fixedNow.plusSeconds(10) })

        val outOk = File(releaseDir, "manifest-ok.json")
        val published = publisher.publish(
            UpdateManifestRequest(
                apkFile = apk,
                metadataFile = metadata,
                downloadUrl = releaseUrl,
                outputFile = outOk,
                previousManifestFile = canonicalPrevFile,
                expectedPublicKeyBase64 = publicBase64,
            ),
        )
        assertEquals(7, published.payload.versionCode)
        assertTrue(outOk.isFile)

        val badPayloadPrevFile = File(releaseDir, "prev-bad-payload.json").apply {
            writeText(
                envelope(payload = malleateBase64TrailingBits(prevPayloadB64), signature = prevSigB64),
                Charsets.UTF_8,
            )
        }
        val outBadPayload = File(releaseDir, "manifest-bad-payload.json")
        val badPayloadErr = assertThrows(IllegalArgumentException::class.java) {
            publisher.publish(
                UpdateManifestRequest(
                    apkFile = apk,
                    metadataFile = metadata,
                    downloadUrl = releaseUrl,
                    outputFile = outBadPayload,
                    previousManifestFile = badPayloadPrevFile,
                ),
            )
        }
        assertInvalidBase64Message(badPayloadErr, "payload", "manifesto anterior")
        assertFalse(outBadPayload.exists())

        for ((name, badSig) in listOf(
            "malleated" to malleateBase64TrailingBits(prevSigB64),
            "unpadded" to prevSigB64.trimEnd('='),
            "whitespace" to "${prevSigB64.take(8)}\n${prevSigB64.drop(8)}",
        )) {
            val badSigPrevFile = File(releaseDir, "prev-bad-sig-$name.json").apply {
                writeText(envelope(payload = prevPayloadB64, signature = badSig), Charsets.UTF_8)
            }
            val outBadSig = File(releaseDir, "manifest-bad-sig-$name.json")
            val badSigErr = assertThrows(IllegalArgumentException::class.java) {
                publisher.publish(
                    UpdateManifestRequest(
                        apkFile = apk,
                        metadataFile = metadata,
                        downloadUrl = releaseUrl,
                        outputFile = outBadSig,
                        previousManifestFile = badSigPrevFile,
                    ),
                )
            }
            assertInvalidBase64Message(badSigErr, "signature", "manifesto anterior")
            assertFalse(outBadSig.exists())
        }

        val outBadKey = File(releaseDir, "manifest-bad-key.json")
        assertThrows(IllegalArgumentException::class.java) {
            publisher.publish(
                UpdateManifestRequest(
                    apkFile = apk,
                    metadataFile = metadata,
                    downloadUrl = releaseUrl,
                    outputFile = outBadKey,
                    previousManifestFile = canonicalPrevFile,
                    expectedPublicKeyBase64 = malleateBase64TrailingBits(publicBase64),
                ),
            )
        }
        assertFalse(outBadKey.exists())
    }

    @Test(timeout = 30_000)
    fun updateKeyVault_loadPublicKeyAcceptsCanonicalAndRejectsTrailingBitsOrUnpaddedWithoutLeakingEnglish() {
        val vaultDir = File(tempFolder.root, "cofre-vault-canonical-pub")
        val vault = UpdateKeyVault(vaultDir)
        val publicBase64 = vault.create()
        assertTrue(publicBase64.endsWith("=="))

        val loaded = vault.loadPublicKey()
        assertEquals(publicBase64, Base64.getEncoder().encodeToString(loaded.encoded))

        val publicKeyFile = File(vaultDir, UpdateKeyVault.PUBLIC_KEY_FILE)
        for (badKey in listOf(malleateBase64TrailingBits(publicBase64), publicBase64.trimEnd('='))) {
            publicKeyFile.writeText(badKey, Charsets.UTF_8)
            val err = assertThrows(IllegalStateException::class.java) {
                vault.loadPublicKey()
            }
            assertTrue(
                "esperava mensagem com 'X.509 SPKI em base64', veio: ${err.message}",
                err.message!!.contains("X.509 SPKI em base64"),
            )
            assertFalse(
                "não deve vazar inglês do JDK: ${err.message}",
                err.message!!.contains("Illegal base64", ignoreCase = true),
            )
            assertNull("não deve expor causa crua do JDK", err.cause)
        }
    }

    private fun malleateBase64TrailingBits(canonicalBase64: String): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val targetIdx = when {
            canonicalBase64.endsWith("==") -> canonicalBase64.length - 3
            canonicalBase64.endsWith("=") -> canonicalBase64.length - 2
            else -> error("Base64 sem padding: $canonicalBase64")
        }
        val charIdx = alphabet.indexOf(canonicalBase64[targetIdx])
        check(charIdx >= 0) { "Caractere Base64 inválido em $targetIdx" }
        val malleated = canonicalBase64.substring(0, targetIdx) +
            alphabet[charIdx xor 1] +
            canonicalBase64.substring(targetIdx + 1)
        assertNotEquals(canonicalBase64, malleated)
        assertArrayEquals(Base64.getDecoder().decode(canonicalBase64), Base64.getDecoder().decode(malleated))
        return malleated
    }

    private fun jsonBytesWithRemainder(baseJson: String, targetRemainder: Int): ByteArray {
        val baseLen = baseJson.toByteArray(Charsets.UTF_8).size
        val extraSpaces = (targetRemainder - (baseLen % 3) + 3) % 3
        val bytes = (baseJson + " ".repeat(extraSpaces)).toByteArray(Charsets.UTF_8)
        assertEquals(targetRemainder, bytes.size % 3)
        return bytes
    }

    private fun signWithPadding(
        privateKey: ECPrivateKey,
        payloadBytes: ByteArray,
        expectedPadding: String,
    ): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        repeat(256) {
            signer.initSign(privateKey)
            signer.update(payloadBytes)
            val encoded = Base64.getEncoder().encodeToString(signer.sign())
            val padding = when {
                encoded.endsWith("==") -> "=="
                encoded.endsWith("=") -> "="
                else -> ""
            }
            if (padding == expectedPadding) return encoded
        }
        error("Não foi possível gerar assinatura ECDSA com padding '$expectedPadding'")
    }

    private fun locateBat(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "Gerar-Codigo-Salao-em-Dia.bat")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("Gerar-Codigo-Salao-em-Dia.bat não encontrado a partir de ${System.getProperty("user.dir")}")
    }
}
