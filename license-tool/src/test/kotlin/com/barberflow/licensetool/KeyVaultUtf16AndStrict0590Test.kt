package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class KeyVaultUtf16AndStrict0590Test {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val fixedNow = Instant.parse("2026-12-27T01:00:00Z")
    private val deviceId = UUID.fromString("10000000-0000-4000-8000-000000000590")
    private val deviceCode = DeviceCode.format(deviceId)

    @Test
    fun vault_recordPreservesUtf16LeAndBeWithAndWithoutTrailingNewline() {
        val keyDir = File(tempFolder.root, "chaves-utf16")
        val keyVault = KeyVault(keyDir)
        keyVault.create("bf-utf16-0590")
        val (kid, privateKey) = keyVault.load()
        val issuer = ActivationIssuer(kid = kid, privateKey = privateKey, clock = { fixedNow })
        val paid = issuer.issuePaid(deviceId, months = 1)
        val trial = issuer.issueTrial(deviceId, days = 7)
        val permanent = issuer.issue(deviceId)

        val cases = listOf(
            Triple("le-sem-eol", byteArrayOf(0xFF.toByte(), 0xFE.toByte()), Charsets.UTF_16LE to ""),
            Triple("le-com-lf", byteArrayOf(0xFF.toByte(), 0xFE.toByte()), Charsets.UTF_16LE to "\n"),
            Triple("le-com-crlf", byteArrayOf(0xFF.toByte(), 0xFE.toByte()), Charsets.UTF_16LE to "\r\n"),
            Triple("le-com-cr", byteArrayOf(0xFF.toByte(), 0xFE.toByte()), Charsets.UTF_16LE to "\r"),
            Triple("be-sem-eol", byteArrayOf(0xFE.toByte(), 0xFF.toByte()), Charsets.UTF_16BE to ""),
            Triple("be-com-lf", byteArrayOf(0xFE.toByte(), 0xFF.toByte()), Charsets.UTF_16BE to "\n"),
            Triple("be-com-crlf", byteArrayOf(0xFE.toByte(), 0xFF.toByte()), Charsets.UTF_16BE to "\r\n"),
        )

        for ((name, bom, encodingAndEol) in cases) {
            val (charset, eol) = encodingAndEol
            val dir = File(tempFolder.root, name).apply { mkdirs() }
            val register = File(dir, KeyVault.REGISTER_FILE)
            val initial = "${KeyVault.CSV_HEADER}\n2026-12-27T00:00:00Z,Salão™,${deviceCode},lic-paid,${paid.token},mensal,${paid.expiresAt}$eol"
            register.writeBytes(bom + initial.toByteArray(charset))

            val vault = KeyVault(dir)
            vault.record(
                deviceCode = deviceCode,
                licenseId = "lic-trial",
                token = trial.token,
                cliente = "José, \"VIP\"",
                tipo = KeyVault.TYPE_TRIAL,
                vence = trial.expiresAt.toString(),
                emitidoEm = fixedNow,
            )
            vault.record(
                deviceCode = deviceCode,
                licenseId = "lic-perm",
                token = permanent,
                cliente = "Maria",
                tipo = KeyVault.TYPE_PERMANENT,
                emitidoEm = fixedNow,
            )

            val bytes = register.readBytes()
            assertEquals("$name: BOM inicial preservado", bom[0], bytes[0])
            assertEquals("$name: BOM inicial preservado", bom[1], bytes[1])
            assertEquals("$name: tamanho deve continuar par", 0, bytes.size % 2)

            val decoded = decodeStrict(bytes.copyOfRange(2, bytes.size), charset)
            assertFalse("$name: não pode ter segundo BOM no corpo", decoded.contains('\uFEFF'))
            val lines = decoded.trimEnd('\n').split(Regex("\r\n|\r|\n"))
            assertEquals("$name: cabeçalho + 3 linhas", 4, lines.size)
            assertTrue("$name: linha gravada com aspas preservada", lines[2].contains("\"José, \"\"VIP\"\"\""))

            assertEquals(
                "$name: paidHistory deve ler todas as linhas UTF-16",
                PaidHistory.Loaded(latestPaidExpiresAt = paid.expiresAt, hasLifetime = true),
                vault.paidHistory(deviceId),
            )
            assertEquals(
                "$name: previousTrials deve ler o teste em UTF-16",
                TrialHistory.Found(latestIssuedAt = fixedNow, count = 1),
                vault.previousTrials(deviceId),
            )
        }
    }

    @Test
    fun vault_recordHandlesBomOnlyUtf16AndRejectsOddHighSurrogateOrUtf32() {
        val keyDir = File(tempFolder.root, "chaves-borda")
        val keyVault = KeyVault(keyDir)
        keyVault.create("bf-borda-0590")
        val (kid, privateKey) = keyVault.load()
        val issuer = ActivationIssuer(kid = kid, privateKey = privateKey, clock = { fixedNow })
        val paid = issuer.issuePaid(deviceId, months = 1)

        // Apenas BOM UTF-16LE (2 bytes): escreve cabeçalho + linha sem repetir o BOM.
        val bomOnlyLeDir = File(tempFolder.root, "bom-only-le").apply { mkdirs() }
        val bomOnlyLe = File(bomOnlyLeDir, KeyVault.REGISTER_FILE).apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        }
        KeyVault(bomOnlyLeDir).record(deviceCode, "lic-1", paid.token, tipo = KeyVault.TYPE_MONTHLY, vence = paid.expiresAt.toString(), emitidoEm = fixedNow)
        val leBytes = bomOnlyLe.readBytes()
        assertEquals(0, leBytes.size % 2)
        val leBody = decodeStrict(leBytes.copyOfRange(2, leBytes.size), Charsets.UTF_16LE)
        assertTrue(leBody.startsWith("${KeyVault.CSV_HEADER}\n"))
        assertFalse(leBody.contains('\uFEFF'))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = paid.expiresAt, hasLifetime = false),
            KeyVault(bomOnlyLeDir).paidHistory(deviceId),
        )

        // Apenas BOM UTF-16BE (2 bytes): escreve cabeçalho + linha sem repetir o BOM.
        val bomOnlyBeDir = File(tempFolder.root, "bom-only-be").apply { mkdirs() }
        val bomOnlyBe = File(bomOnlyBeDir, KeyVault.REGISTER_FILE).apply {
            writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()))
        }
        KeyVault(bomOnlyBeDir).record(deviceCode, "lic-2", paid.token, tipo = KeyVault.TYPE_MONTHLY, vence = paid.expiresAt.toString(), emitidoEm = fixedNow)
        val beBytes = bomOnlyBe.readBytes()
        assertEquals(0, beBytes.size % 2)
        val beBody = decodeStrict(beBytes.copyOfRange(2, beBytes.size), Charsets.UTF_16BE)
        assertTrue(beBody.startsWith("${KeyVault.CSV_HEADER}\n"))
        assertFalse(beBody.contains('\uFEFF'))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = paid.expiresAt, hasLifetime = false),
            KeyVault(bomOnlyBeDir).paidHistory(deviceId),
        )

        // Arquivos corrompidos/não suportados: recusar sem alterar nenhum byte.
        val rejected = listOf(
            "le-impar" to (byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "a".toByteArray(Charsets.UTF_16LE) + byteArrayOf(0x0A)),
            "be-impar" to (byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "a".toByteArray(Charsets.UTF_16BE) + byteArrayOf(0x00)),
            "le-high-surrogate" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0xD8.toByte()),
            "be-high-surrogate" to byteArrayOf(0xFE.toByte(), 0xFF.toByte(), 0xD8.toByte(), 0x00),
            "utf32-le" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00, 0x61, 0x00, 0x00, 0x00),
            "utf32-be" to byteArrayOf(0x00, 0x00, 0xFE.toByte(), 0xFF.toByte(), 0x00, 0x00, 0x00, 0x61),
        )
        for ((name, raw) in rejected) {
            val dir = File(tempFolder.root, name).apply { mkdirs() }
            val register = File(dir, KeyVault.REGISTER_FILE).apply { writeBytes(raw) }
            assertThrows("$name deve recusar gravação", IllegalStateException::class.java) {
                KeyVault(dir).record(deviceCode, "lic-bad", paid.token, emitidoEm = fixedNow)
            }
            assertArrayEquals("$name não pode ter sido modificado", raw, register.readBytes())
        }
    }

    @Test
    fun strictUtf8_rejectsInvalidBytesInKidPublicKeyMetadataAndReferences() {
        // chave-venda.kid com bytes UTF-8 inválidos.
        val vaultDir = File(tempFolder.root, "cofre-kid-utf8")
        val vault = KeyVault(vaultDir)
        vault.create("bf-kid-ok")
        File(vaultDir, KeyVault.KID_FILE).writeBytes(byteArrayOf('b'.code.toByte(), 'f'.code.toByte(), 0xFF.toByte()))
        val kidErr = assertThrows(IllegalStateException::class.java) { vault.load() }
        assertTrue(kidErr.message!!.contains(KeyVault.KID_FILE))
        assertTrue(kidErr.message!!.contains("UTF-8"))

        // chave-atualizacao.pub com bytes UTF-8 inválidos.
        val updateDir = File(tempFolder.root, "cofre-upd-pub-utf8")
        val updateVault = UpdateKeyVault(updateDir)
        updateVault.create()
        File(updateDir, UpdateKeyVault.PUBLIC_KEY_FILE).writeBytes(byteArrayOf('A'.code.toByte(), 0xC3.toByte(), 0x28))
        val pubErr = assertThrows(IllegalStateException::class.java) { updateVault.loadPublicKey() }
        assertTrue(pubErr.message!!.contains("chave pública de atualização"))

        // output-metadata.json com bytes UTF-8 inválidos.
        val releaseDir = File(tempFolder.root, "release-meta-utf8").apply { mkdirs() }
        val apk = File(releaseDir, "android-app-release.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val badMeta = File(releaseDir, "output-metadata.json").apply {
            writeBytes(byteArrayOf('{'.code.toByte(), 0xFF.toByte(), '}'.code.toByte()))
        }
        val publisher = UpdateManifestPublisher(updateVault, clock = { fixedNow })
        val metaErr = assertThrows(IllegalArgumentException::class.java) {
            publisher.readOutputMetadata(badMeta, apk)
        }
        assertTrue(metaErr.message!!.contains("UTF-8"))

        // --anterior e --canal com bytes UTF-8 inválidos.
        val validMeta = File(releaseDir, "valid-metadata.json").apply {
            writeText(
                """{"applicationId":"com.barberflow.app","elements":[{"outputFile":"android-app-release.apk","versionCode":2,"versionName":"0.2.0"}]}""",
                Charsets.UTF_8,
            )
        }
        val badRef = File(releaseDir, "bad-ref.json").apply {
            writeBytes(byteArrayOf('{'.code.toByte(), 0xFF.toByte(), '}'.code.toByte()))
        }
        val outManifest = File(releaseDir, "manifest.json")

        val prevErr = assertThrows(IllegalArgumentException::class.java) {
            publisher.publish(
                UpdateManifestRequest(
                    apkFile = apk,
                    metadataFile = validMeta,
                    downloadUrl = "https://updates.example.test/salao.apk",
                    outputFile = outManifest,
                    previousManifestFile = badRef,
                ),
            )
        }
        assertTrue(prevErr.message!!.contains("UTF-8"))

        val canalErr = assertThrows(IllegalArgumentException::class.java) {
            publisher.publish(
                UpdateManifestRequest(
                    apkFile = apk,
                    metadataFile = validMeta,
                    downloadUrl = "https://updates.example.test/salao.apk",
                    outputFile = outManifest,
                    channelManifestFile = badRef,
                ),
            )
        }
        assertTrue(canalErr.message!!.contains("UTF-8"))
    }

    @Test
    fun keyVaults_enforceSizeLimitOnPrivateKeyAndKid() {
        val dir = File(tempFolder.root, "cofre-pk8-grande")
        val vault = KeyVault(dir)
        vault.create("bf-limite")
        val pkFile = File(dir, KeyVault.PRIVATE_KEY_FILE)
        val kidFile = File(dir, KeyVault.KID_FILE)

        pkFile.writeBytes(ByteArray(4097) { 0x30 })
        val bigPkErr = assertThrows(IllegalStateException::class.java) { vault.load() }
        assertTrue(bigPkErr.message!!.contains("chave de venda"))

        pkFile.writeBytes(ByteArray(0))
        val emptyPkErr = assertThrows(IllegalStateException::class.java) { vault.load() }
        assertTrue(emptyPkErr.message!!.contains("chave de venda"))

        kidFile.writeBytes(ByteArray(4097) { 'a'.code.toByte() })
        val bigKidErr = assertThrows(IllegalStateException::class.java) { vault.load() }
        assertTrue(bigKidErr.message!!.contains(KeyVault.KID_FILE))

        val updDir = File(tempFolder.root, "cofre-upd-pk8-grande")
        val updVault = UpdateKeyVault(updDir)
        updVault.create()
        val updPk = File(updDir, UpdateKeyVault.PRIVATE_KEY_FILE)

        updPk.writeBytes(ByteArray(4097) { 0x30 })
        val bigUpdErr = assertThrows(IllegalStateException::class.java) { updVault.loadPrivateKey() }
        assertTrue(bigUpdErr.message!!.contains("chave de atualização"))

        updPk.writeBytes(ByteArray(0))
        val emptyUpdErr = assertThrows(IllegalStateException::class.java) { updVault.loadPrivateKey() }
        assertTrue(emptyUpdErr.message!!.contains("chave de atualização"))
    }

    @Test
    fun updateKeyVault_createRefusesBrokenSymlink() {
        val dir = File(tempFolder.root, "cofre-upd-symlink").apply { mkdirs() }
        val missingTarget = File(tempFolder.root, "alvo-inexistente.pk8").toPath()
        val linkPath = File(dir, UpdateKeyVault.PRIVATE_KEY_FILE).toPath()
        try {
            Files.createSymbolicLink(linkPath, missingTarget)
        } catch (e: UnsupportedOperationException) {
            Assume.assumeNoException(e)
        } catch (e: IOException) {
            Assume.assumeNoException(e)
        }

        val err = assertThrows(IllegalStateException::class.java) {
            UpdateKeyVault(dir).create()
        }
        assertTrue(err.message!!.contains("Já existe uma chave de atualização"))
    }

    @Test
    fun cli_gerarPermanentReadsClockOnceAndMatchesCsvDate() {
        val dir = File(tempFolder.root, "cofre-relogio-unico")
        KeyVault(dir).create("bf-relogio-0590")
        val calls = AtomicInteger(0)
        val base = Instant.parse("2026-12-27T00:59:55Z")
        val tickingClock = { base.plusSeconds(calls.getAndIncrement() * 10L) }

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exitCode = runCli(
            args = arrayOf("gerar", deviceCode, "--cliente", "Salão Relógio", "--pasta", dir.absolutePath),
            out = PrintStream(out, true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
            clock = tickingClock,
        )

        assertEquals(err.toString(Charsets.UTF_8), 0, exitCode)
        assertEquals("plano permanente deve ler clock() exatamente uma vez", 1, calls.get())

        val token = out.toString(Charsets.UTF_8).trim()
        val claims = SimpleJson.parseObject(
            String(Base64.getUrlDecoder().decode(token.split('.')[1]), Charsets.UTF_8),
        )
        assertEquals(base.toString(), claims["issuedAt"])

        val csvLines = File(dir, KeyVault.REGISTER_FILE).readText(Charsets.UTF_8)
            .removePrefix("\uFEFF")
            .trimEnd('\n')
            .split('\n')
        assertEquals(2, csvLines.size)
        val csvDate = csvLines[1].substringBefore(',')
        assertEquals(base.truncatedTo(ChronoUnit.SECONDS).toString(), csvDate)
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String =
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
}
