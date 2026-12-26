package com.barberflow.app.update

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.nio.charset.CharacterCodingException
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateClientTest {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val config = UpdateConfiguration("https://updates.example.test/manifest.json", Base64.getEncoder().encodeToString(keys.public.encoded))
    private fun rejects(block: () -> Unit) { try { block(); fail("Expected rejection") } catch (_: IllegalArgumentException) { } }
    @Test fun redirectsAreRejectedAndDisconnectedWithoutReadingBody() {
        val connection = FakeConnection(302, "", -1)
        rejects { UpdateClient(config) { connection }.check("com.barberflow.app", 1) }
        assertFalse(connection.instanceFollowRedirects)
        assertFalse(connection.bodyRead)
        assertTrue(connection.disconnected)
    }
    @Test fun unknownLengthCannotExceedBoundAndDeclaredOversizeIsNotRead() {
        val unknown = FakeConnection(200, "x".repeat(16385), -1)
        rejects { UpdateClient(config) { unknown }.check("com.barberflow.app", 1) }
        assertTrue(unknown.disconnected)
        val declared = FakeConnection(200, "", 16385)
        rejects { UpdateClient(config) { declared }.check("com.barberflow.app", 1) }
        assertFalse(declared.bodyRead)
        assertTrue(declared.disconnected)
    }
    @Test fun verifiedResponseUsesFixedEndpointGetAndTimeouts() {
        val payload = JSONObject().put("packageName", "com.barberflow.app").put("versionCode", 2)
            .put("versionName", "0.2.0").put("issuedAt", 1000).put("expiresAt", 2000)
            .put("downloadUrl", "https://updates.example.test/v2").put("sha256", "a".repeat(64)).toString().toByteArray()
        val signature = Signature.getInstance("SHA256withECDSA").apply { initSign(keys.private); update(payload) }.sign()
        val body = JSONObject().put("payload", Base64.getEncoder().encodeToString(payload))
            .put("signature", Base64.getEncoder().encodeToString(signature)).toString()
        val connection = FakeConnection(200, body, body.length.toLong())
        val client = UpdateClient(config) { assertEquals(config.manifestUrl, it.toString()); connection }
        assertEquals(2, client.check("com.barberflow.app", 1) { 1500 }?.versionCode)
        assertEquals("GET", connection.requestMethod)
        assertEquals(15000, connection.connectTimeout)
        assertEquals(15000, connection.readTimeout)
        assertEquals("application/json", connection.headers["Accept"])
        assertEquals(UpdateDownloader.USER_AGENT, connection.headers["User-Agent"])
        assertTrue(connection.disconnected)
    }

    @Test fun assertionErrorFromHttpsStackBecomesIOExceptionAndDisconnects() {
        try {
            UpdateClient(config) { throw AssertionError("getsockname failed: EBADF") }.check("com.barberflow.app", 1)
            fail("Esperava IOException ao capturar AssertionError na abertura HTTPS")
        } catch (error: IOException) {
            assertTrue(error.cause is AssertionError)
            assertEquals(UpdateErrorKind.NETWORK, classifyUpdateError(error))
        }

        val brokenConnection = object : FakeConnection(200, "", -1) {
            override fun getInputStream(): InputStream = object : InputStream() {
                override fun read(): Int = throw AssertionError("ssl read assertion")
                override fun read(b: ByteArray, off: Int, len: Int): Int = throw AssertionError("ssl read assertion")
            }
        }
        try {
            UpdateClient(config) { brokenConnection }.check("com.barberflow.app", 1)
            fail("Esperava IOException ao capturar AssertionError durante leitura HTTPS")
        } catch (error: IOException) {
            assertTrue(error.cause is AssertionError)
            assertEquals(UpdateErrorKind.NETWORK, classifyUpdateError(error))
        }
        assertTrue(brokenConnection.disconnected)
    }

    @Test fun invalidUtf8ManifestThrowsIOExceptionWhileValidReplacementCharIsDecoded() {
        val invalidBytes = byteArrayOf('{'.code.toByte(), '"'.code.toByte(), 0xFF.toByte(), '"'.code.toByte(), '}'.code.toByte())
        val invalidConnection = FakeBytesConnection(200, invalidBytes, invalidBytes.size.toLong())
        try {
            UpdateClient(config) { invalidConnection }.read("com.barberflow.app", 1) { 1500 }
            fail("Esperava IOException para UTF-8 inválido")
        } catch (error: IOException) {
            assertTrue("causa deve ser CharacterCodingException", error.cause is CharacterCodingException)
            assertEquals(UpdateErrorKind.NETWORK, classifyUpdateError(error))
        }
        assertTrue(invalidConnection.disconnected)

        val replacementPayload = JSONObject().put("packageName", "com.barberflow.app").put("versionCode", 2)
            .put("versionName", "0.2.0").put("issuedAt", 1000).put("expiresAt", 2000)
            .put("downloadUrl", "https://updates.example.test/v2\uFFFD").put("sha256", "a".repeat(64))
            .toString().toByteArray(Charsets.UTF_8)
        val signature = Signature.getInstance("SHA256withECDSA").apply { initSign(keys.private); update(replacementPayload) }.sign()
        val validBytes = JSONObject().put("payload", Base64.getEncoder().encodeToString(replacementPayload))
            .put("signature", Base64.getEncoder().encodeToString(signature)).toString().toByteArray(Charsets.UTF_8)
        val validConnection = FakeBytesConnection(200, validBytes, validBytes.size.toLong())
        assertEquals(2, UpdateClient(config) { validConnection }.check("com.barberflow.app", 1) { 1500 }?.versionCode)
        assertTrue(validConnection.disconnected)
    }

    private class FakeBytesConnection(code: Int, private val rawBody: ByteArray, length: Long) : FakeConnection(code, "", length) {
        override fun getInputStream(): InputStream = ByteArrayInputStream(rawBody).also { bodyRead = true }
    }

    private open class FakeConnection(private val code: Int, private val body: String, private val length: Long) : HttpsURLConnection(URL("https://updates.example.test/manifest.json")) {
        var disconnected = false
        var bodyRead = false
        val headers = linkedMapOf<String, String>()
        override fun setRequestProperty(key: String?, value: String?) {
            super.setRequestProperty(key, value)
            if (key != null && value != null) headers[key] = value
        }
        override fun getResponseCode() = code
        override fun getContentLengthLong() = length
        override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray()).also { bodyRead = true }
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getCipherSuite() = "TEST_ONLY"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
}
