package com.barberflow.app

import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HealthPanelPluralization0588Test {

    @Test
    fun `formatOutboxCountsLine uses plural forms when all counts are zero`() {
        val counts = DiagnosticOutboxCounts(
            pending = 0L,
            sent = 0L,
            failed = 0L,
            uncertain = 0L,
            cancelled = 0L,
            unknown = 0L,
        )
        assertEquals(
            "Respostas: 0 pendentes, 0 falhas, 0 incertas, 0 marcadas como enviadas, 0 canceladas.",
            formatOutboxCountsLine(counts),
        )
    }

    @Test
    fun `formatOutboxCountsLine uses singular forms when all counts are one`() {
        val counts = DiagnosticOutboxCounts(
            pending = 1L,
            sent = 1L,
            failed = 1L,
            uncertain = 1L,
            cancelled = 1L,
            unknown = 1L,
        )
        assertEquals(
            "Respostas: 1 pendente, 1 falha, 1 incerta, 1 marcada como enviada, 1 cancelada.",
            formatOutboxCountsLine(counts),
        )
    }

    @Test
    fun `formatOutboxCountsLine uses plural forms when all counts are two`() {
        val counts = DiagnosticOutboxCounts(
            pending = 2L,
            sent = 2L,
            failed = 2L,
            uncertain = 2L,
            cancelled = 2L,
            unknown = 2L,
        )
        assertEquals(
            "Respostas: 2 pendentes, 2 falhas, 2 incertas, 2 marcadas como enviadas, 2 canceladas.",
            formatOutboxCountsLine(counts),
        )
    }

    @Test
    fun `formatOutboxCountsLine pluralizes each of the five terms independently across 0 1 2 combinations`() {
        val values = listOf(0L, 1L, 2L)
        for (pending in values) {
            for (failed in values) {
                for (uncertain in values) {
                    for (sent in values) {
                        for (cancelled in values) {
                            val counts = DiagnosticOutboxCounts(
                                pending = pending,
                                sent = sent,
                                failed = failed,
                                uncertain = uncertain,
                                cancelled = cancelled,
                                unknown = 0L,
                            )
                            val expectedPending = if (pending == 1L) "1 pendente" else "$pending pendentes"
                            val expectedFailed = if (failed == 1L) "1 falha" else "$failed falhas"
                            val expectedUncertain = if (uncertain == 1L) "1 incerta" else "$uncertain incertas"
                            val expectedSent = if (sent == 1L) {
                                "1 marcada como enviada"
                            } else {
                                "$sent marcadas como enviadas"
                            }
                            val expectedCancelled = if (cancelled == 1L) "1 cancelada" else "$cancelled canceladas"
                            val expected = "Respostas: $expectedPending, $expectedFailed, " +
                                "$expectedUncertain, $expectedSent, $expectedCancelled."
                            assertEquals(expected, formatOutboxCountsLine(counts))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `formatUnknownOutboxNotice returns null when count is zero or negative`() {
        assertNull(formatUnknownOutboxNotice(0L))
        assertNull(formatUnknownOutboxNotice(-1L))
    }

    @Test
    fun `formatUnknownOutboxNotice uses singular when count is one`() {
        assertEquals(
            "Há 1 registro com estado não reconhecido; procure suporte com o diagnóstico.",
            formatUnknownOutboxNotice(1L),
        )
    }

    @Test
    fun `formatUnknownOutboxNotice uses plural when count is two or more`() {
        assertEquals(
            "Há 2 registros com estado não reconhecido; procure suporte com o diagnóstico.",
            formatUnknownOutboxNotice(2L),
        )
        assertEquals(
            "Há 12 registros com estado não reconhecido; procure suporte com o diagnóstico.",
            formatUnknownOutboxNotice(12L),
        )
    }
}
