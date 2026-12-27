package com.barberflow.app.licensing

import com.barberflow.app.update.StrictManifestJson
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.AlgorithmParameters
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.Locale
import java.util.UUID

data class VerifiedLicense(val licenseId: UUID, val businessId: UUID, val deviceId: UUID,
    val plan: String, val status: String, val issuedAt: Instant, val expiresAt: Instant?)

/** Only caller-pinned keys are trusted. No network or local entitlement mutation. */
class LicenseVerifier(keys: Map<String, PublicKey>) {
    private val trustedKeys = keys.toMap()

    /** Null is a rejected cache. Callers must keep automation paused and permit data export. */
    fun verify(token: String, businessId: UUID, deviceId: UUID, now: Instant): VerifiedLicense? = try {
        require(token.length in 1..16_384)
        val parts = token.split('.')
        require(parts.size == 3)
        val header = json(decode(parts[0]))
        require(header.keys == HEADER_KEYS)
        require(header.text("alg") == "ES256" && header.text("typ") == "JWT")
        val key = trustedKeys[header.text("kid")] as? ECPublicKey ?: error("Untrusted key")
        val p256 = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        require(key.params.curve == p256.curve && key.params.generator == p256.generator &&
            key.params.order == p256.order && key.params.cofactor == p256.cofactor)
        val signature = decode(parts[2])
        require(signature.size == 64)
        val valid = Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
            verify(joseToDer(signature))
        }
        require(valid)
        val claims = json(decode(parts[1]))
        require(claims.keys == CLAIM_KEYS)
        // StrictManifestJson decodifica inteiros JSON como Long.
        require(claims["version"] == 1L)
        val id = claims.uuid("licenseId")
        val business = claims.uuid("businessId")
        val device = claims.uuid("deviceId")
        require(business == businessId && device == deviceId)
        val plan = claims.text("plan")
        val status = claims.text("status")
        require(plan in setOf("trial", "monthly", "lifetime"))
        require(status in setOf("trialing", "active", "past_due"))
        val issued = Instant.parse(claims.text("issuedAt"))
        require(!issued.isAfter(now.plusSeconds(300)))
        val expiry = if (claims["expiresAt"] == null) null else Instant.parse(claims.text("expiresAt"))
        if (plan == "lifetime") require(status == "active" && expiry == null)
        else require(expiry != null && expiry.isAfter(now) && expiry.isAfter(issued))
        VerifiedLicense(id, business, device, plan, status, issued, expiry)
    } catch (_: Exception) {
        // Untrusted cache input is an expected rejection; never log tokens or claims.
        null
    }

    private fun decode(segment: String): ByteArray {
        require(segment.isNotEmpty() && segment.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' })
        val decoded = Base64.getUrlDecoder().decode(segment)
        require(Base64.getUrlEncoder().withoutPadding().encodeToString(decoded) == segment)
        return decoded
    }

    private fun json(bytes: ByteArray): Map<String, Any?> =
        StrictManifestJson.parseObject(decodeStrictUtf8(bytes))

    private fun Map<String, Any?>.text(name: String): String =
        this[name] as? String ?: error("Expected string")

    private fun Map<String, Any?>.uuid(name: String): UUID {
        val raw = text(name)
        val result = UUID.fromString(raw)
        require(result.toString() == raw.lowercase(Locale.ROOT))
        return result
    }

    private fun joseToDer(signature: ByteArray): ByteArray {
        fun integer(offset: Int): ByteArray {
            var first = offset
            while (first < offset + 31 && signature[first] == 0.toByte()) first++
            val value = signature.copyOfRange(first, offset + 32)
            val positive = if (value[0].toInt() and 0x80 != 0) byteArrayOf(0) + value else value
            return byteArrayOf(0x02, positive.size.toByte()) + positive
        }
        val values = integer(0) + integer(32)
        return byteArrayOf(0x30, values.size.toByte()) + values
    }

    private companion object {
        val HEADER_KEYS = setOf("alg", "typ", "kid")
        val CLAIM_KEYS = setOf("version", "licenseId", "businessId", "deviceId", "plan", "status", "issuedAt", "expiresAt")
    }
}

internal fun decodeStrictUtf8(bytes: ByteArray): String =
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
