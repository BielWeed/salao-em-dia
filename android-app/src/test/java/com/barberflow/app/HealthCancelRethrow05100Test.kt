package com.barberflow.app

import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import com.barberflow.app.diagnostics.DiagnosticSafetySnapshot
import com.barberflow.app.diagnostics.DiagnosticSnapshot
import com.barberflow.app.ui.FeedbackKind
import com.barberflow.app.ui.operationalExecute
import com.barberflow.app.ui.runInsideOverlay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class HealthCancelRethrow05100Test {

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
    fun `captureSnapshotAfterAcknowledge returns snapshot on success and null on non-cancellation exception`() = runBlocking {
        val expected = sampleSnapshot()
        assertEquals(expected, captureSnapshotAfterAcknowledge { expected })
        assertNull(captureSnapshotAfterAcknowledge { throw IOException("falha transitória") })
    }

    @Test(timeout = 30_000)
    fun `captureSnapshotAfterAcknowledge rethrows CancellationException`() = runBlocking {
        val expected = CancellationException("cancelado durante recarga")
        val caught = try {
            captureSnapshotAfterAcknowledge { throw expected }
            null
        } catch (cancelled: CancellationException) {
            cancelled
        }
        assertNotNull("CancellationException deve ser relançada", caught)
        assertEquals("cancelado durante recarga", caught?.message)
    }

    @Test(timeout = 30_000)
    fun `captureSnapshotAfterAcknowledge CancellationException stops execution without UI error`() = runBlocking {
        val overlayErrors = CopyOnWriteArrayList<String>()
        val feedbackEvents = CopyOnWriteArrayList<Pair<String, FeedbackKind>>()
        val busyChanges = CopyOnWriteArrayList<Boolean>()
        val continuedPastCapture = AtomicBoolean(false)
        val scopeJob = Job()
        val captureStarted = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<DiagnosticSnapshot>()
        val execute = operationalExecute(
            scope = CoroutineScope(coroutineContext + scopeJob),
            dispatcher = Dispatchers.IO,
            onBusyChange = { busyChanges += it },
            onFeedback = { message, kind -> feedbackEvents += message to kind },
        )

        execute {
            runInsideOverlay(
                onError = { overlayErrors += it },
                mainDispatcher = Dispatchers.Default,
            ) {
                captureSnapshotAfterAcknowledge {
                    captureStarted.complete(Unit)
                    gate.await()
                }
                continuedPastCapture.set(true)
                ""
            }
        }

        captureStarted.await()
        scopeJob.cancel()
        scopeJob.join()

        assertFalse("não pode continuar após cancelamento em capture", continuedPastCapture.get())
        assertTrue("CancellationException não pode acionar onError da UI", overlayErrors.isEmpty())
        assertTrue("CancellationException não pode publicar feedback de erro", feedbackEvents.isEmpty())
        assertEquals(listOf(true, false), busyChanges.toList())
    }
}
