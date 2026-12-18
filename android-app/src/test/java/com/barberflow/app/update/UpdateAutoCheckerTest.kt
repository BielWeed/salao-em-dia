package com.barberflow.app.update

import java.io.IOException
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UpdateAutoCheckerTest {
    private val publicKeyBase64: String = Base64.getEncoder().encodeToString(
        KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
            .public
            .encoded,
    )
    private val manifestUrl = "https://updates.example.test/manifest.json"

    private class MemoryTimestampStore(
        var lastMs: Long = 0L,
        var lastFailureMs: Long = 0L,
    ) : UpdateCheckTimestampStore {
        var reads = 0
        var writes = 0

        override fun readLastCheckMs(): Long {
            reads += 1
            return lastMs
        }

        override fun writeLastCheckMs(timestampMs: Long) {
            writes += 1
            lastMs = timestampMs
        }

        override fun readLastFailureMs(): Long {
            reads += 1
            return lastFailureMs
        }

        override fun writeLastFailureMs(timestampMs: Long) {
            writes += 1
            lastFailureMs = timestampMs
        }
    }

    private fun sampleUpdate(expiresAt: Long) = VerifiedUpdate(
        versionCode = 6,
        versionName = "0.5.0",
        downloadUrl = "https://github.com/barberflow/app/releases/download/v0.5.0/app.apk",
        sha256 = "a".repeat(64),
        expiresAt = expiresAt,
    )

    @Test(timeout = 30_000)
    fun `unconfigured update channel never runs or touches store`() {
        val store = MemoryTimestampStore()
        var fetchCalls = 0

        val emptyUrlChecker = UpdateAutoChecker(
            manifestUrl = "",
            publicKey = "",
            store = store,
            now = { 10_000L },
            fetcher = {
                fetchCalls += 1
                sampleUpdate(expiresAt = 99_999L)
            },
        )

        assertFalse(emptyUrlChecker.isConfigured())
        assertFalse(emptyUrlChecker.shouldRun())
        assertNull(emptyUrlChecker.checkIfDue())
        assertEquals(0, fetchCalls)
        assertEquals(0, store.reads)
        assertEquals(0, store.writes)
    }

    @Test(timeout = 30_000)
    fun `auto check respects one hour throttle and runs again once one hour passes`() {
        val store = MemoryTimestampStore()
        var currentNow = 1_000_000_000L
        var fetchCalls = 0
        val expected = sampleUpdate(expiresAt = currentNow + 86_400_000L)

        val checker = UpdateAutoChecker(
            manifestUrl = manifestUrl,
            publicKey = publicKeyBase64,
            store = store,
            now = { currentNow },
            fetcher = {
                fetchCalls += 1
                expected
            },
        )

        assertTrue(checker.isConfigured())
        assertTrue(checker.shouldRun())

        // 1ª abertura: roda.
        assertEquals(expected, checker.checkIfDue())
        assertEquals(1, fetchCalls)
        assertEquals(currentNow, store.lastMs)

        // 1 ms antes de completar 1 h: ainda bloqueado.
        currentNow += UpdateAutoChecker.INTERVAL_MS - 1L
        assertFalse(checker.shouldRun())
        assertNull(checker.checkIfDue())
        assertEquals(1, fetchCalls)

        // Exatamente 1 h depois da 1ª checagem: roda de novo.
        currentNow += 1L
        assertTrue(checker.shouldRun())
        assertEquals(expected, checker.checkIfDue())
        assertEquals(2, fetchCalls)
        assertEquals(currentNow, store.lastMs)
    }

    @Test(timeout = 30_000)
    fun `network failure during auto check is swallowed silently and allows retry after 15 minutes without burning the one hour window`() {
        val store = MemoryTimestampStore()
        var currentNow = 2_000_000_000L
        var fetchCalls = 0
        var shouldFail = true
        val expected = sampleUpdate(expiresAt = currentNow + 86_400_000L)

        val checker = UpdateAutoChecker(
            manifestUrl = manifestUrl,
            publicKey = publicKeyBase64,
            store = store,
            now = { currentNow },
            fetcher = {
                fetchCalls += 1
                if (shouldFail) throw IOException("offline")
                expected
            },
        )

        assertNull(checker.checkIfDue())
        assertEquals(1, fetchCalls)
        assertEquals("falha não pode gravar o carimbo de sucesso de 1 h", 0L, store.lastMs)
        assertEquals(currentNow, store.lastFailureMs)

        // 1 ms antes de completar 15 min: ainda aguarda para não virar tempestade de tentativas.
        currentNow += UpdateAutoChecker.FAILURE_RETRY_INTERVAL_MS - 1L
        assertFalse(checker.shouldRun())
        assertNull(checker.checkIfDue())
        assertEquals(1, fetchCalls)

        // Exatamente 15 min depois da falha: tenta de novo e, no sucesso, passa a valer a janela de 1 h.
        shouldFail = false
        currentNow += 1L
        assertTrue(checker.shouldRun())
        assertEquals(expected, checker.checkIfDue())
        assertEquals(2, fetchCalls)
        assertEquals(currentNow, store.lastMs)
        assertEquals(0L, store.lastFailureMs)

        currentNow += UpdateAutoChecker.INTERVAL_MS - 1L
        assertFalse(checker.shouldRun())
        assertNull(checker.checkIfDue())
        assertEquals(2, fetchCalls)
    }

    @Test(timeout = 30_000)
    fun `clock moving backwards does not permanently block auto check`() {
        val store = MemoryTimestampStore(lastMs = 5_000_000_000L)
        val currentNow = 1_000_000_000L
        var fetchCalls = 0
        val expected = sampleUpdate(expiresAt = currentNow + 86_400_000L)

        val checker = UpdateAutoChecker(
            manifestUrl = manifestUrl,
            publicKey = publicKeyBase64,
            store = store,
            now = { currentNow },
            fetcher = {
                fetchCalls += 1
                expected
            },
        )

        assertTrue(checker.shouldRun())
        assertEquals(expected, checker.checkIfDue())
        assertEquals(1, fetchCalls)
        assertEquals(currentNow, store.lastMs)
    }

    @Test(timeout = 30_000)
    fun `out of validity and security rejection are swallowed silently during auto check`() {
        val validityChecker = UpdateAutoChecker(
            manifestUrl = manifestUrl,
            publicKey = publicKeyBase64,
            store = MemoryTimestampStore(),
            now = { 3_000_000_000L },
            fetcher = { throw UpdateManifestValidityException() },
        )
        assertNull(validityChecker.checkIfDue())

        val securityChecker = UpdateAutoChecker(
            manifestUrl = manifestUrl,
            publicKey = publicKeyBase64,
            store = MemoryTimestampStore(),
            now = { 3_000_000_000L },
            fetcher = { throw IllegalArgumentException("Update manifest rejected") },
        )
        assertNull(securityChecker.checkIfDue())
    }

    @Test(timeout = 30_000)
    fun `cancelled auto check does not consume the one hour throttle window`() {
        val store = MemoryTimestampStore()
        val currentNow = 4_000_000_000L
        val expected = sampleUpdate(expiresAt = currentNow + 86_400_000L)
        var fetchCalls = 0
        var shouldCancel = true

        val checker = UpdateAutoChecker(
            manifestUrl = manifestUrl,
            publicKey = publicKeyBase64,
            store = store,
            now = { currentNow },
            fetcher = {
                fetchCalls += 1
                if (shouldCancel) throw CancellationException("left Hoje tab")
                expected
            },
        )

        try {
            checker.checkIfDue()
            fail("Esperava propagação de CancellationException")
        } catch (_: CancellationException) {
        }
        assertEquals(1, fetchCalls)
        assertEquals("Cancelamento não pode gravar lastCheckMs e queimar a janela de 1 h", 0, store.writes)
        assertEquals(0L, store.lastMs)
        assertTrue(checker.shouldRun(currentNow))

        shouldCancel = false
        assertEquals(expected, checker.checkIfDue())
        assertEquals(2, fetchCalls)
        assertEquals(currentNow, store.lastMs)
    }

    // Decisão do dono (18/12): versão nova publicada tem de aparecer em até ~1 h, não em 6–12 h.
    // Os outros testes usam a constante e passariam com qualquer valor; este trava o número.
    @Test
    fun `update checks run at most one hour apart both on open and in the background`() {
        assertEquals(60L * 60_000L, UpdateAutoChecker.INTERVAL_MS)
        assertEquals(60L * 60_000L, UpdateBackgroundCheck.INTERVAL_MS)
    }
}
