package com.barberflow.app.licensing

import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationStore
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LicenseVerifierStrictJson0590Test {
    private val pair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    private val verifier = LicenseVerifier(mapOf("fixture" to pair.public))
    private val device = UUID.fromString("20000000-0000-4000-8000-000000000590")
    private val otherDevice = UUID.fromString("20000000-0000-4000-8000-000000000591")
    private val licenseId = UUID.fromString("30000000-0000-4000-8000-000000000590")
    private val now = Instant.parse("2026-12-27T01:00:00Z")
    private val issued = now.minusSeconds(10)
    private val expires = now.plusSeconds(3600)

    private val validHeader = """{"alg":"ES256","typ":"JWT","kid":"fixture"}"""

    private fun validClaims(
        versionLiteral: String = "1",
        deviceId: UUID = device,
        plan: String = "lifetime",
        status: String = "active",
        expiresLiteral: String = "null",
    ): String =
        """{"version":$versionLiteral,"licenseId":"$licenseId","businessId":"$deviceId","deviceId":"$deviceId","plan":"$plan","status":"$status","issuedAt":"$issued","expiresAt":$expiresLiteral}"""

    private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun signRaw(headerBytes: ByteArray, claimsBytes: ByteArray): String {
        val input = "${encode(headerBytes)}.${encode(claimsBytes)}"
        val sig = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initSign(pair.private)
            update(input.toByteArray(Charsets.US_ASCII))
            sign()
        }
        return "$input.${encode(sig)}"
    }

    private fun sign(headerJson: String = validHeader, claimsJson: String = validClaims()): String =
        signRaw(headerJson.toByteArray(Charsets.UTF_8), claimsJson.toByteArray(Charsets.UTF_8))

    @Test
    fun verify_acceptsStrictJsonLifetimeTrialMonthlyAndReorderedHeader() {
        val lifetime = verifier.verify(
            sign(
                headerJson = """{"kid":"fix\u0074ure","typ":"JWT","alg":"ES256"}""",
                claimsJson = validClaims(plan = "lifetime", status = "active", expiresLiteral = "null"),
            ),
            businessId = device,
            deviceId = device,
            now = now,
        )
        assertNotNull(lifetime)
        assertEquals("lifetime", lifetime!!.plan)
        assertNull(lifetime.expiresAt)

        val trial = verifier.verify(
            sign(claimsJson = validClaims(plan = "trial", status = "trialing", expiresLiteral = "\"$expires\"")),
            businessId = device,
            deviceId = device,
            now = now,
        )
        assertNotNull(trial)
        assertEquals(expires, trial!!.expiresAt)

        val monthly = verifier.verify(
            sign(claimsJson = validClaims(plan = "monthly", status = "active", expiresLiteral = "\"$expires\"")),
            businessId = device,
            deviceId = device,
            now = now,
        )
        assertNotNull(monthly)
        assertEquals("monthly", monthly!!.plan)
    }

    @Test
    fun verify_rejectsDuplicateKeysAndCommentsEvenWhenValidlySigned() {
        val duplicateHeader = """{"alg":"none","alg":"ES256","typ":"JWT","kid":"fixture"}"""
        assertNull(verifier.verify(sign(headerJson = duplicateHeader), device, device, now))

        val duplicateVersionClaims =
            """{"version":2,"version":1,"licenseId":"$licenseId","businessId":"$device","deviceId":"$device","plan":"lifetime","status":"active","issuedAt":"$issued","expiresAt":null}"""
        assertNull(verifier.verify(sign(claimsJson = duplicateVersionClaims), device, device, now))

        val duplicatePlanClaims =
            """{"version":1,"licenseId":"$licenseId","businessId":"$device","deviceId":"$device","plan":"trial","plan":"lifetime","status":"active","issuedAt":"$issued","expiresAt":null}"""
        assertNull(verifier.verify(sign(claimsJson = duplicatePlanClaims), device, device, now))

        val headerBlockComment = """{/*c*/"alg":"ES256","typ":"JWT","kid":"fixture"}"""
        val headerLineComment = "{\"alg\":\"ES256\", // c\n\"typ\":\"JWT\",\"kid\":\"fixture\"}"
        val headerHashComment = "{\"alg\":\"ES256\", # c\n\"typ\":\"JWT\",\"kid\":\"fixture\"}"
        for (badHeader in listOf(headerBlockComment, headerLineComment, headerHashComment)) {
            assertNull(verifier.verify(sign(headerJson = badHeader), device, device, now))
        }

        val claimsBlockComment = """{/*c*/"version":1,"licenseId":"$licenseId","businessId":"$device","deviceId":"$device","plan":"lifetime","status":"active","issuedAt":"$issued","expiresAt":null}"""
        val claimsLineComment = "{\"version\":1, // c\n\"licenseId\":\"$licenseId\",\"businessId\":\"$device\",\"deviceId\":\"$device\",\"plan\":\"lifetime\",\"status\":\"active\",\"issuedAt\":\"$issued\",\"expiresAt\":null}"
        val claimsHashComment = "{\"version\":1, # c\n\"licenseId\":\"$licenseId\",\"businessId\":\"$device\",\"deviceId\":\"$device\",\"plan\":\"lifetime\",\"status\":\"active\",\"issuedAt\":\"$issued\",\"expiresAt\":null}"
        for (badClaims in listOf(claimsBlockComment, claimsLineComment, claimsHashComment)) {
            assertNull(verifier.verify(sign(claimsJson = badClaims), device, device, now))
        }
    }

    @Test
    fun verify_rejectsNonCanonicalVersionLiteralsAndInvalidUtf8Bytes() {
        for (badVersion in listOf("1.0", "\"1\"", "01", "1e0", "true", "null", "2")) {
            assertNull(
                "version=$badVersion deve ser recusado",
                verifier.verify(sign(claimsJson = validClaims(versionLiteral = badVersion)), device, device, now),
            )
        }

        val badHeaderBytes = """{"alg":"ES256","typ":"JWT","kid":"bad_X"}""".toByteArray(Charsets.UTF_8).also {
            it[it.indexOf('X'.code.toByte())] = 0xFF.toByte()
        }
        assertNull(verifier.verify(signRaw(badHeaderBytes, validClaims().toByteArray(Charsets.UTF_8)), device, device, now))

        val badClaimsBytes = validClaims(plan = "life_X").toByteArray(Charsets.UTF_8).also {
            it[it.indexOf('X'.code.toByte())] = 0xFF.toByte()
        }
        assertNull(verifier.verify(signRaw(validHeader.toByteArray(Charsets.UTF_8), badClaimsBytes), device, device, now))
    }

    @Test
    fun controller_declaredClaimsRejectsInvalidUtf8CommentsAndDuplicateKeys() = runBlocking {
        val store = MemoryStore()
        val controller = ActivationController(store, verifier, { device })
        controller.initialize()

        // Controle positivo: token válido de outro aparelho é classificado como WRONG_DEVICE.
        val validOther = sign(
            claimsJson = validClaims(
                deviceId = otherDevice,
                plan = "monthly",
                status = "active",
                expiresLiteral = "\"$expires\"",
            ),
        )
        assertEquals(ActivationResult.WRONG_DEVICE, controller.activate(validOther))

        // Com comentário, chave duplicada ou byte UTF-8 inválido, falha fechado como INVALID_CODE.
        val dupOther =
            """{"version":1,"licenseId":"$licenseId","businessId":"$otherDevice","deviceId":"$otherDevice","plan":"monthly","plan":"monthly","status":"active","issuedAt":"$issued","expiresAt":"$expires"}"""
        assertEquals(ActivationResult.INVALID_CODE, controller.activate(sign(claimsJson = dupOther)))

        val commentOther =
            """{/*x*/"version":1,"licenseId":"$licenseId","businessId":"$otherDevice","deviceId":"$otherDevice","plan":"monthly","status":"active","issuedAt":"$issued","expiresAt":"$expires"}"""
        assertEquals(ActivationResult.INVALID_CODE, controller.activate(sign(claimsJson = commentOther)))

        val invalidUtf8Other = validClaims(
            deviceId = otherDevice,
            plan = "monthly",
            status = "active",
            expiresLiteral = "\"$expires\"",
        ).replace("\"monthly\"", "\"m_X_y\"").toByteArray(Charsets.UTF_8).also {
            it[it.indexOf('X'.code.toByte())] = 0xFF.toByte()
        }
        assertEquals(
            ActivationResult.INVALID_CODE,
            controller.activate(signRaw(validHeader.toByteArray(Charsets.UTF_8), invalidUtf8Other)),
        )
    }

    private class MemoryStore : ActivationStore {
        private var value: String? = null
        override fun read(): String? = value
        override fun write(value: String) { this.value = value }
        override fun clear() { value = null }
    }
}
