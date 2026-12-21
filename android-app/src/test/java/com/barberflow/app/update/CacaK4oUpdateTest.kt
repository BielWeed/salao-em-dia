package com.barberflow.app.update

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

/**
 * Caca K4o (21/12/2026), achado do Gemini (verificado): o vigia avisava na bandeja (e gravava a versao avisada e o diagnostico
 * "available:N") para uma leitura que a K4d acabava de recusar por ser atrasada. Agora so avisa quando a oferta foi aceita.
 */
class CacaK4oUpdateTest : CacaK4UpdateBase() {
    private var readerCalls = 0

    private fun trayNotice() =
        shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(UpdateNotification.NOTIFICATION_ID)

    @Test fun `caca K4o - the watchdog reads an older manifest that offers a lower version - no notice, no notified version, no available diagnostic`() {
        val (v7, _) = cachedOffer(7, issuedAt = 3_000L)
        UpdateRuntime.setAvailableUpdateForTest(v7)
        val v6 = update(6)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> readerCalls++; ManifestReading(v6, 1_000L) }

        UpdateBackgroundCheck.runIfDue(app)

        assertTrue("a consulta de fato rodou", readerCalls > 0)
        assertEquals("a oferta segue na 7", v7, store.readCachedUpdate())
        assertNull("nenhum aviso na bandeja", trayNotice())
        assertNotEquals("a versao avisada nao virou a 6", 6, store.readLastNotifiedVersionCode())
        assertNotEquals("available:6", store.readLastBackgroundDiagnostic())
    }

    @Test fun `caca K4o control - the watchdog reads a newer manifest with a higher version - the notice is posted as before`() {
        val (v7, _) = cachedOffer(7, issuedAt = 3_000L)
        UpdateRuntime.setAvailableUpdateForTest(v7)
        val v8 = update(8)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> readerCalls++; ManifestReading(v8, 5_000L) }

        UpdateBackgroundCheck.runIfDue(app)

        assertTrue(readerCalls > 0)
        assertEquals(v8, store.readCachedUpdate())
        assertNotNull(trayNotice())
        assertEquals(8, store.readLastNotifiedVersionCode())
        assertEquals("available:8", store.readLastBackgroundDiagnostic())
    }
}
