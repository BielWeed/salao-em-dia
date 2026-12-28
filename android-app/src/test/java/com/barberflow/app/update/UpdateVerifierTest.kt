package com.barberflow.app.update

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateVerifierTest {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val config get() = UpdateConfiguration("https://updates.example.test/manifest.json", Base64.getEncoder().encodeToString(keys.public.encoded))
    private fun payload() = JSONObject().put("packageName", "com.barberflow.app").put("versionCode", 2)
        .put("versionName", "0.2.0").put("issuedAt", 1000L).put("expiresAt", 2000L)
        .put("downloadUrl", "https://updates.example.test/download/2").put("sha256", "a".repeat(64))
    private fun signed(value: JSONObject): String {
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        val signature = Signature.getInstance("SHA256withECDSA").apply { initSign(keys.private); update(bytes) }.sign()
        return JSONObject().put("payload", Base64.getEncoder().encodeToString(bytes))
            .put("signature", Base64.getEncoder().encodeToString(signature)).toString()
    }
    private fun verify(value: JSONObject, version: Int = 1) = UpdateVerifier(config).verify(signed(value), "com.barberflow.app", version, 1500)
    private fun rejectsSecurity(block: () -> Unit) {
        try {
            block()
            fail("Expected security rejection")
        } catch (e: IllegalArgumentException) {
            assertFalse("Esperava rejeição de segurança, não erro de validade", e is UpdateManifestValidityException)
            assertEquals("Update manifest rejected", e.message)
        }
    }
    private fun rejectsValidity(block: () -> Unit) {
        try {
            block()
            fail("Expected validity exception")
        } catch (_: UpdateManifestValidityException) {
        }
    }
    private fun rejects(block: () -> Unit) { try { block(); fail("Expected rejection") } catch (_: IllegalArgumentException) { } }
    @Test(timeout = 30_000) fun signedNewVersionAcceptedAndCurrentVersionIsNotAnUpdate() {
        assertEquals(2, verify(payload())?.versionCode)
        assertNull(verify(payload(), 2))
        assertNull(verify(payload(), 3))
    }
    @Test(timeout = 30_000) fun signatureAndPackageMustMatch() {
        val envelope = JSONObject(signed(payload())).put("signature", Base64.getEncoder().encodeToString(ByteArray(70)))
        rejectsSecurity { UpdateVerifier(config).verify(envelope.toString(), "com.barberflow.app", 1, 1500) }
        rejectsSecurity { verify(payload().put("packageName", "another.app")) }
    }
    @Test(timeout = 30_000) fun expiredOrFutureValidManifestThrowsValidityException() {
        rejectsValidity { verify(payload().put("expiresAt", 1500L)) }
        rejectsValidity { verify(payload().put("expiresAt", 1499L)) }
        rejectsValidity { verify(payload().put("issuedAt", 1501L).put("expiresAt", 2000L)) }
    }
    @Test(timeout = 30_000) fun expiredManifestWithBadSignatureOrInvalidFieldsStillRejectedAsSecurity() {
        val expiredPayload = payload().put("expiresAt", 1200L)
        val tampered = JSONObject(signed(expiredPayload)).put("signature", Base64.getEncoder().encodeToString(ByteArray(70)))
        rejectsSecurity { UpdateVerifier(config).verify(tampered.toString(), "com.barberflow.app", 1, 1500) }
        rejectsSecurity { verify(expiredPayload.put("packageName", "another.app")) }
        rejectsSecurity { verify(payload().put("issuedAt", 2000L).put("expiresAt", 2000L)) }
        rejectsSecurity { verify(payload().put("issuedAt", -1L).put("expiresAt", 2000L)) }
    }
    @Test(timeout = 30_000) fun validityUpTo180DaysAcceptedAndOver180DaysRejectedAsSecurity() {
        val maxWindow = 1000L + 180L * 86_400_000L
        assertEquals(2, verify(payload().put("expiresAt", maxWindow))?.versionCode)
        rejectsSecurity { verify(payload().put("expiresAt", maxWindow + 1L)) }
        rejectsSecurity { verify(payload().put("expiresAt", 1000L + 181L * 86_400_000L)) }
    }
    @Test(timeout = 30_000) fun downloadUrlOnAnotherHttpsHostIsAccepted() {
        val githubUrl = "https://github.com/barberflow/releases/releases/download/v0.2.0/barberflow.apk"
        val cdnUrl = "https://objects.githubusercontent.com/github-production-release-asset/barberflow.apk"
        assertEquals(githubUrl, verify(payload().put("downloadUrl", githubUrl))?.downloadUrl)
        assertEquals(cdnUrl, verify(payload().put("downloadUrl", cdnUrl))?.downloadUrl)
    }
    @Test(timeout = 30_000) fun downloadUrlStillRequiresStandardHttps() {
        listOf(
            "http://updates.example.test/app",
            "http://github.com/org/repo/app.apk",
            "https://updates.example.test:444/app",
            "https://user@updates.example.test/app",
            "https://user:pass@updates.example.test/app",
            "https://updates.example.test/app#frag",
            "https://updates.example.test/app#",
            "https://updates.example.test/app#%20",
            "javascript:alert(1)",
        ).forEach {
            rejects { verify(payload().put("downloadUrl", it)) }
        }
        val upperHttps = "HTTPS://updates.example.test/app.apk"
        assertEquals(upperHttps, verify(payload().put("downloadUrl", upperHttps))?.downloadUrl)
    }
    @Test(timeout = 30_000) fun strictTypesLengthsAndFieldsRejected() {
        rejects { verify(payload().put("versionCode", "2")) }
        rejects { verify(payload().put("sha256", "oops")) }
        rejects { verify(payload().put("versionName", "bad\nversion")) }
        rejects { verify(payload().put("unexpected", true)) }
        rejects { UpdateVerifier(config).verify("x".repeat(16385), "com.barberflow.app", 1, 1500) }
    }
    @Test(timeout = 30_000) fun configurationRequiresHttpsAndPinnedP256PublicKey() {
        rejects { UpdateConfiguration("http://updates.example.test/a", config.publicKey) }
        rejects { UpdateConfiguration("https://user@updates.example.test/a", config.publicKey) }
        rejects { UpdateConfiguration("https://updates.example.test/a#frag", config.publicKey) }
        rejects { UpdateConfiguration("https://updates.example.test/a#", config.publicKey) }
        assertEquals("HTTPS", UpdateConfiguration("HTTPS://updates.example.test/a", config.publicKey).origin.scheme)
        rejects { UpdateConfiguration(config.manifestUrl, "not a key") }
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        rejects { UpdateConfiguration(config.manifestUrl, Base64.getEncoder().encodeToString(other.public.encoded)) }
    }
    private fun signedRaw(payloadJson: String): String = signedRawBytes(payloadJson.toByteArray(Charsets.UTF_8))
    private fun signedRawBytes(bytes: ByteArray): String {
        val signature = Signature.getInstance("SHA256withECDSA").apply { initSign(keys.private); update(bytes) }.sign()
        return JSONObject().put("payload", Base64.getEncoder().encodeToString(bytes))
            .put("signature", Base64.getEncoder().encodeToString(signature)).toString()
    }
    @Test(timeout = 30_000) fun leadingSingleBomAcceptedAndDoubleBomOrBomOverLimitRejected() {
        val valid = signed(payload())
        val verifier = UpdateVerifier(config)
        assertEquals(2, verifier.verify("\uFEFF$valid", "com.barberflow.app", 1, 1500)?.versionCode)
        rejectsSecurity { verifier.verify("\uFEFF\uFEFF$valid", "com.barberflow.app", 1, 1500) }

        val validBytes = valid.toByteArray(Charsets.UTF_8).size
        val exactLimit = valid + " ".repeat(UpdateVerifier.MAX_BYTES - validBytes)
        assertEquals(UpdateVerifier.MAX_BYTES, exactLimit.toByteArray(Charsets.UTF_8).size)
        assertEquals(2, verifier.verify(exactLimit, "com.barberflow.app", 1, 1500)?.versionCode)

        // BOM UTF-8 ocupa 3 bytes: mesmo cabendo sem contar o BOM, o tamanho bruto excede MAX_BYTES.
        val overLimitWithBom = "\uFEFF" + valid + " ".repeat(UpdateVerifier.MAX_BYTES - validBytes - 2)
        assertEquals(UpdateVerifier.MAX_BYTES + 1, overLimitWithBom.toByteArray(Charsets.UTF_8).size)
        rejectsSecurity { verifier.verify(overLimitWithBom, "com.barberflow.app", 1, 1500) }
    }
    @Test(timeout = 30_000) fun trailingGarbageCommentsAndDuplicateKeysRejected() {
        val verifier = UpdateVerifier(config)
        val valid = signed(payload())
        assertEquals(2, verifier.verify("$valid \r\n\t", "com.barberflow.app", 1, 1500)?.versionCode)
        listOf(
            "$valid lixo",
            "$valid{}",
            "$valid // comentario",
            "$valid /* comentario */",
            "$valid # comentario",
        ).forEach { rejectsSecurity { verifier.verify(it, "com.barberflow.app", 1, 1500) } }

        val outer = JSONObject(valid)
        val p = outer.getString("payload")
        val s = outer.getString("signature")
        rejectsSecurity { verifier.verify("""{"payload":"$p","payload":"$p","signature":"$s"}""", "com.barberflow.app", 1, 1500) }
        rejectsSecurity { verifier.verify("""{"\u0070ayload":"$p","payload":"$p","signature":"$s"}""", "com.barberflow.app", 1, 1500) }

        val validPayload = payload().toString()
        val duplicatePayload = validPayload.replaceFirst(
            "\"packageName\":\"com.barberflow.app\",",
            "\"packageName\":\"com.barberflow.app\",\"packageName\":\"com.barberflow.app\",",
        )
        assertNotEquals(validPayload, duplicatePayload)
        rejectsSecurity { verifier.verify(signedRaw(duplicatePayload), "com.barberflow.app", 1, 1500) }
        rejectsSecurity { verifier.verify(signedRaw("$validPayload // comentario"), "com.barberflow.app", 1, 1500) }
        rejectsSecurity { verifier.verify(signedRaw("$validPayload lixo"), "com.barberflow.app", 1, 1500) }
        rejectsSecurity { verifier.verify(signedRaw("\uFEFF$validPayload"), "com.barberflow.app", 1, 1500) }
        rejectsSecurity { verifier.verify(signedRawBytes(byteArrayOf(0x7B, 0xFF.toByte(), 0x7D)), "com.barberflow.app", 1, 1500) }
        rejectsSecurity {
            val badNumber = validPayload.replace("\"versionCode\":2", "\"versionCode\":02")
            assertNotEquals(validPayload, badNumber)
            verifier.verify(signedRaw(badNumber), "com.barberflow.app", 1, 1500)
        }
        rejectsSecurity {
            val decimalVersion = validPayload.replace("\"versionCode\":2", "\"versionCode\":2.0")
            assertNotEquals(validPayload, decimalVersion)
            verifier.verify(signedRaw(decimalVersion), "com.barberflow.app", 1, 1500)
        }
    }
    @Test(timeout = 30_000) fun invalidUnicodeEscapeTrailingCommaMaxDepthAndStrictUtf8Rejected() {
        val verifier = UpdateVerifier(config)
        val valid = signed(payload())
        val outer = JSONObject(valid)
        val p = outer.getString("payload")
        val s = outer.getString("signature")

        // Escapes \u com sinal (+ ou -) são aceitos por toIntOrNull(16), mas inválidos em RFC 8259.
        rejectsSecurity { verifier.verify("""{"\u+070ayload":"$p","signature":"$s"}""", "com.barberflow.app", 1, 1500) }
        rejectsSecurity { verifier.verify("""{"\u-001":"$p","signature":"$s"}""", "com.barberflow.app", 1, 1500) }
        val validPayload = payload().toString()
        val signedPlusEscape = validPayload.replaceFirst("\"packageName\"", "\"\\u+070ackageName\"")
        assertNotEquals(validPayload, signedPlusEscape)
        rejectsSecurity { verifier.verify(signedRaw(signedPlusEscape), "com.barberflow.app", 1, 1500) }
        val signedMinusEscape = validPayload.replaceFirst("\"versionName\":\"0.2.0\"", "\"versionName\":\"\\u-001\"")
        assertNotEquals(validPayload, signedMinusEscape)
        rejectsSecurity { verifier.verify(signedRaw(signedMinusEscape), "com.barberflow.app", 1, 1500) }

        // Trailing comma no envelope e no payload.
        rejectsSecurity { verifier.verify("""{"payload":"$p","signature":"$s",}""", "com.barberflow.app", 1, 1500) }
        val trailingCommaPayload = validPayload.dropLast(1) + ",}"
        rejectsSecurity { verifier.verify(signedRaw(trailingCommaPayload), "com.barberflow.app", 1, 1500) }

        // Profundidade acima de MAX_DEPTH (32).
        val deepArray = "[".repeat(33) + "]".repeat(33)
        val deepPayload = validPayload.dropLast(1) + ",\"extra\":$deepArray}"
        rejectsSecurity { verifier.verify(signedRaw(deepPayload), "com.barberflow.app", 1, 1500) }

        // Isola CodingErrorAction.REPORT: U+FFFD válido passa em downloadUrl, byte 0xFF cru na mesma posição falha.
        val controlUrl = "https://updates.example.test/app\uFFFD"
        val controlPayload = payload().put("downloadUrl", controlUrl).toString()
        assertEquals(controlUrl, verifier.verify(signedRaw(controlPayload), "com.barberflow.app", 1, 1500)?.downloadUrl)

        val marker = "__BAD_UTF8__"
        val markerBytes = payload().put("downloadUrl", "https://updates.example.test/app$marker").toString().toByteArray(Charsets.UTF_8)
        val markerPattern = marker.toByteArray(Charsets.UTF_8)
        val idx = (0..(markerBytes.size - markerPattern.size)).firstOrNull { start ->
            markerPattern.indices.all { offset -> markerBytes[start + offset] == markerPattern[offset] }
        } ?: error("marker missing")
        val badUtf8Bytes = markerBytes.copyOfRange(0, idx) + byteArrayOf(0xFF.toByte()) +
            markerBytes.copyOfRange(idx + markerPattern.size, markerBytes.size)
        rejectsSecurity { verifier.verify(signedRawBytes(badUtf8Bytes), "com.barberflow.app", 1, 1500) }
    }
    private fun malleateBase64TrailingBits(canonicalBase64: String): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val targetIdx = when {
            canonicalBase64.endsWith("==") -> canonicalBase64.length - 3
            canonicalBase64.endsWith("=") -> canonicalBase64.length - 2
            else -> error("Expected padded Base64: $canonicalBase64")
        }
        val charIdx = alphabet.indexOf(canonicalBase64[targetIdx])
        check(charIdx >= 0) { "Invalid Base64 char at $targetIdx" }
        val malleated = canonicalBase64.substring(0, targetIdx) +
            alphabet[charIdx xor 1] +
            canonicalBase64.substring(targetIdx + 1)
        assertNotEquals(canonicalBase64, malleated)
        assertArrayEquals(Base64.getDecoder().decode(canonicalBase64), Base64.getDecoder().decode(malleated))
        return malleated
    }
    private fun payloadWithRemainder(targetRemainder: Int): ByteArray {
        val base = payload().toString()
        val baseLen = base.toByteArray(Charsets.UTF_8).size
        val extraSpaces = (targetRemainder - (baseLen % 3) + 3) % 3
        val bytes = (base + " ".repeat(extraSpaces)).toByteArray(Charsets.UTF_8)
        assertEquals(targetRemainder, bytes.size % 3)
        return bytes
    }
    private fun signWithPadding(payloadBytes: ByteArray, expectedPadding: String): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        repeat(256) {
            signer.initSign(keys.private)
            signer.update(payloadBytes)
            val encoded = Base64.getEncoder().encodeToString(signer.sign())
            val padding = when {
                encoded.endsWith("==") -> "=="
                encoded.endsWith("=") -> "="
                else -> ""
            }
            if (padding == expectedPadding) return encoded
        }
        error("Could not generate ECDSA signature with padding '$expectedPadding'")
    }
    @Test(timeout = 30_000) fun canonicalBase64RequiredForPublicKeyPayloadAndSignature() {
        val canonicalPub = Base64.getEncoder().encodeToString(keys.public.encoded)
        assertTrue(canonicalPub.endsWith("=="))
        assertEquals(
            canonicalPub,
            UpdateConfiguration(config.manifestUrl, canonicalPub).publicKey,
        )

        val unpaddedPub = canonicalPub.trimEnd('=')
        assertArrayEquals(keys.public.encoded, Base64.getDecoder().decode(unpaddedPub))
        listOf(
            malleateBase64TrailingBits(canonicalPub),
            unpaddedPub,
            " $canonicalPub",
            "$canonicalPub ",
            "${canonicalPub.take(8)} ${canonicalPub.drop(8)}",
            "${canonicalPub.take(8)}\n${canonicalPub.drop(8)}",
            "${canonicalPub.take(8)}\r\n${canonicalPub.drop(8)}",
            "${canonicalPub.dropLast(1)}A",
            "$canonicalPub=",
        ).forEach { badPub ->
            rejects { UpdateConfiguration(config.manifestUrl, badPub) }
        }

        val verifier = UpdateVerifier(config)
        for ((rem, expectedPadding) in listOf(1 to "==", 2 to "=")) {
            val payloadBytes = payloadWithRemainder(rem)
            val payloadB64 = Base64.getEncoder().encodeToString(payloadBytes)
            assertTrue(payloadB64.endsWith(expectedPadding))
            val sigB64 = signWithPadding(payloadBytes, expectedPadding)

            val validEnvelope = JSONObject().put("payload", payloadB64).put("signature", sigB64).toString()
            assertEquals(2, verifier.verify(validEnvelope, "com.barberflow.app", 1, 1500)?.versionCode)

            val unpaddedPayload = payloadB64.trimEnd('=')
            assertArrayEquals(payloadBytes, Base64.getDecoder().decode(unpaddedPayload))
            listOf(
                malleateBase64TrailingBits(payloadB64),
                unpaddedPayload,
                " $payloadB64",
                "$payloadB64 ",
                "${payloadB64.take(8)} ${payloadB64.drop(8)}",
                "${payloadB64.take(8)}\n${payloadB64.drop(8)}",
                "${payloadB64.take(8)}\r\n${payloadB64.drop(8)}",
                "$payloadB64=",
            ).forEach { badPayload ->
                val badEnvelope = JSONObject().put("payload", badPayload).put("signature", sigB64).toString()
                rejectsSecurity { verifier.verify(badEnvelope, "com.barberflow.app", 1, 1500) }
            }

            val unpaddedSig = sigB64.trimEnd('=')
            assertArrayEquals(Base64.getDecoder().decode(sigB64), Base64.getDecoder().decode(unpaddedSig))
            listOf(
                malleateBase64TrailingBits(sigB64),
                unpaddedSig,
                " $sigB64",
                "$sigB64 ",
                "${sigB64.take(8)} ${sigB64.drop(8)}",
                "${sigB64.take(8)}\n${sigB64.drop(8)}",
                "${sigB64.take(8)}\r\n${sigB64.drop(8)}",
                "$sigB64=",
            ).forEach { badSig ->
                val badEnvelope = JSONObject().put("payload", payloadB64).put("signature", badSig).toString()
                rejectsSecurity { verifier.verify(badEnvelope, "com.barberflow.app", 1, 1500) }
            }
        }
    }
    @Test(timeout = 30_000) fun strictManifestJsonRejectsUnpairedSurrogatesAndPreservesValidPairs() {
        val invalidJsonStrings = listOf(
            "\"\\uD800\"",
            "\"\\uDBFF\"",
            "\"\\uD800a\"",
            "\"\\uD800\\uD800\"",
            "\"\\uD800\\u0041\"",
            "\"\\uD800\\uD83D\\uDE00\"",
            "\"\\uD800\\n\"",
            "\"\\uDC00\"",
            "\"\\uDFFF\"",
            "\"a\\uDC00\"",
            "\"\\uDE00\\uD83D\"",
            "\"\\uD83D" + '\uDE00' + "\"",
            "\"" + '\uD83D' + "\\uDE00\"",
            "\"" + '\uD800' + "\"",
            "\"" + '\uD800' + "a\"",
            "\"" + '\uDC00' + "\"",
            "\"a" + '\uDC00' + "\"",
            "\"" + '\uDE00' + '\uD83D' + "\"",
            "\"" + '\uD800',
        )
        for (raw in invalidJsonStrings) {
            rejects { StrictManifestJson.parseObject("{\"v\":$raw}") }
            if (raw.endsWith('"')) {
                rejects { StrictManifestJson.parseObject("{$raw:1}") }
            }
        }

        val parsed = StrictManifestJson.parseObject(
            "{\"escaped\":\"\\uD83D\\uDE00\",\"literal\":\"😀\",\"min\":\"\\uD800\\uDC00\",\"max\":\"\\uDBFF\\uDFFF\",\"\\uD83D\\uDE00\":\"ok\",\"before\":\"\\uD7FF\",\"after\":\"\\uE000\"}",
        )
        assertEquals("😀", parsed["escaped"])
        assertEquals("😀", parsed["literal"])
        assertEquals("\uD800\uDC00", parsed["min"])
        assertEquals("\uDBFF\uDFFF", parsed["max"])
        assertEquals("ok", parsed["😀"])
        assertEquals("\uD7FF", parsed["before"])
        assertEquals("\uE000", parsed["after"])

        val verifier = UpdateVerifier(config)
        val highInPayload = """{"packageName":"com.barberflow.app","versionCode":2,"versionName":"0.2.0","issuedAt":1000,"expiresAt":2000,"downloadUrl":"https://updates.example.test/\uD800","sha256":"${"a".repeat(64)}"}"""
        rejectsSecurity { verifier.verify(signedRaw(highInPayload), "com.barberflow.app", 1, 1500) }

        val lowInPayload = """{"packageName":"com.barberflow.app","versionCode":2,"versionName":"0.2.0","issuedAt":1000,"expiresAt":2000,"downloadUrl":"https://updates.example.test/\uDC00","sha256":"${"a".repeat(64)}"}"""
        rejectsSecurity { verifier.verify(signedRaw(lowInPayload), "com.barberflow.app", 1, 1500) }
    }
}
