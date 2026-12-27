package com.barberflow.app

import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import com.barberflow.app.diagnostics.DiagnosticSafetySnapshot
import com.barberflow.app.diagnostics.DiagnosticSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HealthDiagStaging05100Test {

    private fun sampleSnapshot(): DiagnosticSnapshot = DiagnosticSnapshot(
        safety = DiagnosticSafetySnapshot(
            paused = false,
            operationalConsent = true,
            testConsent = false,
            listenerConnected = true,
            notificationPermission = true,
            licenseAllowed = true,
            androidApi = 34,
            appVersionCode = 103,
        ),
        schemaVersion = 12,
        totalClients = 5L,
        totalAppointments = 9L,
        outbox = DiagnosticOutboxCounts(
            pending = 1L,
            sent = 4L,
            failed = 0L,
            uncertain = 0L,
            cancelled = 2L,
            unknown = 0L,
        ),
    )

    @Test(timeout = 30_000)
    fun `writeDiagnosticJsonToUri writes payload flushes and skips cleanup on success`() = runBlocking {
        val expected = sampleSnapshot()
        val buffer = ByteArrayOutputStream()
        var flushCalls = 0
        var flushedBeforeClose = false
        var closed = false
        val deleteCalls = AtomicInteger(0)

        val returned = writeDiagnosticJsonToUri(
            captureReport = { expected },
            openOutput = {
                object : OutputStream() {
                    override fun write(b: Int) {
                        buffer.write(b)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        buffer.write(b, off, len)
                    }

                    override fun flush() {
                        flushCalls++
                    }

                    override fun close() {
                        flushedBeforeClose = flushCalls > 0
                        closed = true
                    }
                }
            },
            deleteDestination = {
                deleteCalls.incrementAndGet()
                true
            },
        )

        assertEquals(expected, returned)
        assertEquals(expected.toJson(), buffer.toString(Charsets.UTF_8.name()))
        assertTrue("flush() deve ser chamado antes de fechar", flushCalls >= 1 && flushedBeforeClose)
        assertTrue("stream deve ser fechado no sucesso", closed)
        assertEquals("sucesso não deve acionar cleanup do destino", 0, deleteCalls.get())
    }

    @Test(timeout = 30_000)
    fun `writeDiagnosticJsonToUri cleans up on write failure and keeps IOException`() = runBlocking {
        val expected = sampleSnapshot()
        val deleteCalls = AtomicInteger(0)
        var closed = false

        val failure = runCatching {
            writeDiagnosticJsonToUri(
                captureReport = { expected },
                openOutput = {
                    object : OutputStream() {
                        override fun write(b: Int) {
                            throw IOException("ENOSPC simulated")
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            throw IOException("ENOSPC simulated")
                        }

                        override fun close() {
                            closed = true
                        }
                    }
                },
                deleteDestination = {
                    deleteCalls.incrementAndGet()
                    throw SecurityException("provider delete unsupported")
                },
            )
        }.exceptionOrNull()

        assertTrue("esperava IOException original; veio $failure", failure is IOException)
        assertEquals("ENOSPC simulated", failure?.message)
        assertTrue("stream deve ser fechado mesmo com erro em write", closed)
        assertEquals("falha pós-abertura deve acionar cleanup uma vez", 1, deleteCalls.get())
    }

    @Test(timeout = 30_000)
    fun `writeDiagnosticJsonToUri cleans up on flush failure without hiding error`() = runBlocking {
        val expected = sampleSnapshot()
        val deleteCalls = AtomicInteger(0)
        var closed = false

        val failure = runCatching {
            writeDiagnosticJsonToUri(
                captureReport = { expected },
                openOutput = {
                    object : OutputStream() {
                        override fun write(b: Int) = Unit

                        override fun write(b: ByteArray, off: Int, len: Int) = Unit

                        override fun flush() {
                            throw IOException("flush ENOSPC")
                        }

                        override fun close() {
                            closed = true
                        }
                    }
                },
                deleteDestination = {
                    deleteCalls.incrementAndGet()
                    true
                },
            )
        }.exceptionOrNull()

        assertTrue("esperava IOException de flush; veio $failure", failure is IOException)
        assertEquals("flush ENOSPC", failure?.message)
        assertTrue("stream deve ser fechado após falha no flush", closed)
        assertEquals("falha no flush deve acionar cleanup uma vez", 1, deleteCalls.get())
    }

    @Test(timeout = 30_000)
    fun `writeDiagnosticJsonToUri skips cleanup if open fails or returns null`() = runBlocking {
        val expected = sampleSnapshot()
        val deleteCalls = AtomicInteger(0)

        val nullStreamFailure = runCatching {
            writeDiagnosticJsonToUri(
                captureReport = { expected },
                openOutput = { null },
                deleteDestination = {
                    deleteCalls.incrementAndGet()
                    true
                },
            )
        }.exceptionOrNull()

        assertTrue(nullStreamFailure is IllegalStateException)
        assertEquals("não deve apagar destino se openOutput retornou null", 0, deleteCalls.get())

        val openFailure = runCatching {
            writeDiagnosticJsonToUri(
                captureReport = { expected },
                openOutput = { throw IOException("open denied") },
                deleteDestination = {
                    deleteCalls.incrementAndGet()
                    true
                },
            )
        }.exceptionOrNull()

        assertTrue(openFailure is IOException)
        assertEquals("open denied", openFailure?.message)
        assertFalse("deleteCalls ainda deve ser zero", deleteCalls.get() != 0)
    }
}
