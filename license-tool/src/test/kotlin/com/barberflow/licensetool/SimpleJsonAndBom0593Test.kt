package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SimpleJsonAndBom0593Test {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val fixedNow = Instant.parse("2026-12-27T01:00:00Z")
    private val deviceId = UUID.fromString("10000000-0000-4000-8000-000000000593")
    private val deviceCode = DeviceCode.format(deviceId)

    @Test
    fun parseObject_rejectsUnpairedEscapedAndLiteralSurrogatesInValuesAndKeys() {
        val invalidJsonStrings = listOf(
            "\"\\uD800\"",
            "\"\\uDBFF\"",
            "\"\\uDC00\"",
            "\"\\uDFFF\"",
            "\"\\uD83D\\u0041\"",
            "\"\\uD83D\\uD83D\\uDE00\"",
            "\"\\uDE00\\uD83D\"",
            "\"\\uD83D\\n\"",
            "\"\\uD83D" + '\uDE00' + "\"",
            "\"" + '\uD800' + "\"",
            "\"" + '\uDC00' + "\"",
            "\"" + '\uD83D' + "\\uDE00\"",
            "\"" + '\uDE00' + '\uD83D' + "\"",
            "\"" + '\uD800',
        )
        for (raw in invalidJsonStrings) {
            assertThrows("valor deveria ser recusado: $raw", IllegalArgumentException::class.java) {
                SimpleJson.parseObject("{\"v\":$raw}")
            }
            if (raw.endsWith('"')) {
                assertThrows("chave deveria ser recusada: $raw", IllegalArgumentException::class.java) {
                    SimpleJson.parseObject("{$raw:1}")
                }
            }
        }
    }

    @Test
    fun parseObject_preservesValidSurrogatePairsAndAdjacentBmpChars() {
        val parsed = SimpleJson.parseObject(
            "{\"literal\":\"😀\",\"escaped\":\"\\uD83D\\uDE00\",\"min\":\"\\uD800\\uDC00\",\"max\":\"\\uDBFF\\uDFFF\",\"\\uD83D\\uDE00\":\"ok\",\"before\":\"\\uD7FF\",\"after\":\"\\uE000\"}",
        )
        assertEquals("😀", parsed["literal"])
        assertEquals("😀", parsed["escaped"])
        assertEquals("\uD800\uDC00", parsed["min"])
        assertEquals("\uDBFF\uDFFF", parsed["max"])
        assertEquals("ok", parsed["😀"])
        assertEquals("\uD7FF", parsed["before"])
        assertEquals("\uE000", parsed["after"])
    }

    @Test
    fun escapeString_preservesValidPairsAndRejectsUnpairedSurrogates() {
        assertEquals("\"😀\"", SimpleJson.escapeString("😀"))
        assertEquals("\"\uD83D\uDE00\"", SimpleJson.escapeString("\uD83D\uDE00"))
        assertEquals("\"\uD800\uDC00\"", SimpleJson.escapeString("\uD800\uDC00"))
        assertEquals("\"\uDBFF\uDFFF\"", SimpleJson.escapeString("\uDBFF\uDFFF"))

        val invalidValues = listOf(
            "\uD800",
            "\uDBFF",
            "\uDC00",
            "\uDFFF",
            "\uD800a",
            "\uD800\uD83D\uDE00",
            "\uDE00\uD83D",
            "😀\uD800",
            "\uD83D\uDE00\uDE00",
        )
        for (value in invalidValues) {
            assertThrows(IllegalArgumentException::class.java) {
                SimpleJson.escapeString(value)
            }
        }
    }

    @Test
    fun vault_recordOnUtf8BomOnlyWritesSingleBomHeaderAndTwoLines() {
        val keyVault = KeyVault(File(tempFolder.root, "chaves"))
        keyVault.create("bf-bom-0593")
        val (kid, privateKey) = keyVault.load()
        val issuer = ActivationIssuer(kid = kid, privateKey = privateKey, clock = { fixedNow })
        val paid = issuer.issuePaid(deviceId, months = 1)
        val trial = issuer.issueTrial(deviceId, days = 7)

        val dir = File(tempFolder.root, "bom-utf8-only").apply { mkdirs() }
        val register = File(dir, KeyVault.REGISTER_FILE).apply {
            writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
        }

        val vault = KeyVault(dir)
        vault.record(
            deviceCode = deviceCode,
            licenseId = "lic-paid",
            token = paid.token,
            cliente = "Pessoa fictícia",
            tipo = KeyVault.TYPE_MONTHLY,
            vence = paid.expiresAt.toString(),
            emitidoEm = fixedNow,
        )

        val bytes = register.readBytes()
        assertArrayEquals(
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()),
            bytes.copyOfRange(0, 3),
        )
        val decoded = decodeStrictUtf8(bytes)
        assertEquals("deve haver um único BOM UTF-8", 1, decoded.count { it == '\uFEFF' })
        assertTrue(decoded.startsWith('\uFEFF'))
        val lines = decoded.removePrefix("\uFEFF").trimEnd('\n').split('\n')
        assertEquals(2, lines.size)
        assertEquals(KeyVault.CSV_HEADER, lines[0])
        assertTrue(lines[1].contains("lic-paid"))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = paid.expiresAt, hasLifetime = false),
            vault.paidHistory(deviceId),
        )

        vault.record(
            deviceCode = deviceCode,
            licenseId = "lic-trial",
            token = trial.token,
            cliente = "Pessoa fictícia",
            tipo = KeyVault.TYPE_TRIAL,
            vence = trial.expiresAt.toString(),
            emitidoEm = fixedNow,
        )
        val afterSecond = decodeStrictUtf8(register.readBytes())
        assertEquals(1, afterSecond.count { it == '\uFEFF' })
        assertEquals(3, afterSecond.removePrefix("\uFEFF").trimEnd('\n').split('\n').size)
        assertEquals(TrialHistory.Found(latestIssuedAt = fixedNow, count = 1), vault.previousTrials(deviceId))
    }

    @Test
    fun vault_recordPreservesThreeByteNonBomAndEmptyFileBehavior() {
        val keyVault = KeyVault(File(tempFolder.root, "chaves-ctl"))
        keyVault.create("bf-ctl-0593")
        val (kid, privateKey) = keyVault.load()
        val issuer = ActivationIssuer(kid = kid, privateKey = privateKey, clock = { fixedNow })
        val paid = issuer.issuePaid(deviceId, months = 1)

        // 3 bytes comuns ("abc"): não é BOM UTF-8, mantém needsHeader = false e needsLeadingNewline = true.
        val abcDir = File(tempFolder.root, "three-bytes-abc").apply { mkdirs() }
        val abcRegister = File(abcDir, KeyVault.REGISTER_FILE).apply { writeBytes("abc".toByteArray(Charsets.UTF_8)) }
        KeyVault(abcDir).record(deviceCode, "lic-abc", paid.token, tipo = KeyVault.TYPE_MONTHLY, vence = paid.expiresAt.toString(), emitidoEm = fixedNow)
        val abcDecoded = decodeStrictUtf8(abcRegister.readBytes())
        assertTrue("deve separar com quebra de linha sem inserir cabeçalho", abcDecoded.startsWith("abc\n2026-12-27T01:00:00Z,"))
        assertFalse(abcDecoded.contains(KeyVault.CSV_HEADER))
        assertEquals(0, abcDecoded.count { it == '\uFEFF' })

        // 3 bytes quase BOM (EF BB BE): não deve ser tratado como BOM UTF-8.
        val nearBomDir = File(tempFolder.root, "three-bytes-near-bom").apply { mkdirs() }
        val nearBomRegister = File(nearBomDir, KeyVault.REGISTER_FILE).apply {
            writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBE.toByte()))
        }
        KeyVault(nearBomDir).record(deviceCode, "lic-near", paid.token, tipo = KeyVault.TYPE_MONTHLY, vence = paid.expiresAt.toString(), emitidoEm = fixedNow)
        val nearBytes = nearBomRegister.readBytes()
        assertArrayEquals(
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBE.toByte(), '\n'.code.toByte()),
            nearBytes.copyOfRange(0, 4),
        )
        assertFalse(String(nearBytes.copyOfRange(4, nearBytes.size), Charsets.UTF_8).startsWith(KeyVault.CSV_HEADER))

        // Controle: arquivo vazio continua recebendo BOM UTF-8 único + cabeçalho + linha.
        val emptyDir = File(tempFolder.root, "empty").apply { mkdirs() }
        val emptyRegister = File(emptyDir, KeyVault.REGISTER_FILE)
        KeyVault(emptyDir).record(deviceCode, "lic-empty", paid.token, tipo = KeyVault.TYPE_MONTHLY, vence = paid.expiresAt.toString(), emitidoEm = fixedNow)
        val emptyDecoded = decodeStrictUtf8(emptyRegister.readBytes())
        assertEquals(1, emptyDecoded.count { it == '\uFEFF' })
        assertTrue(emptyDecoded.startsWith("\uFEFF${KeyVault.CSV_HEADER}\n"))
        assertEquals(2, emptyDecoded.removePrefix("\uFEFF").trimEnd('\n').split('\n').size)
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
}
