package com.barberflow.app.agenda

import com.barberflow.app.runAskOnScreenClearingSignature
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.QUESTION_LOST_NOTICE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class NovoAgendamentoReconciliationTest {

    @Test(timeout = 30_000)
    fun `reconcileCatalogSelection clears deactivated or unlinked selection without swapping when one option remains`() {
        // Profissional p1 saiu da lista e só restou p2: limpa para "" e suprime auto-seleção.
        val cleared = reconcileCatalogSelection(
            currentId = "p1",
            visibleIds = listOf("p2"),
            suppressAutoSelect = false,
        )
        assertEquals(CatalogSelectionUpdate(selectedId = "", suppressAutoSelect = true, cleared = true), cleared)

        // Na recomposição seguinte com "" e suppressAutoSelect=true, NÃO troca silenciosamente para p2.
        val stayedEmpty = reconcileCatalogSelection(
            currentId = cleared.selectedId,
            visibleIds = listOf("p2"),
            suppressAutoSelect = cleared.suppressAutoSelect,
        )
        assertEquals(CatalogSelectionUpdate(selectedId = "", suppressAutoSelect = true, cleared = false), stayedEmpty)

        // Quando não houve descarte prévio (abertura inicial com 1 item), continua auto-selecionando.
        val initialSingle = reconcileCatalogSelection(
            currentId = "",
            visibleIds = listOf("p2"),
            suppressAutoSelect = false,
        )
        assertEquals(CatalogSelectionUpdate(selectedId = "p2", suppressAutoSelect = false, cleared = false), initialSingle)

        // Escolha ainda válida permanece intacta.
        val kept = reconcileCatalogSelection(
            currentId = "s1",
            visibleIds = listOf("s1", "s2"),
            suppressAutoSelect = false,
        )
        assertEquals(CatalogSelectionUpdate(selectedId = "s1", suppressAutoSelect = false, cleared = false), kept)

        // Lista vazia limpa sem erro e mantém supressão.
        val emptyList = reconcileCatalogSelection(
            currentId = "s1",
            visibleIds = emptyList(),
            suppressAutoSelect = false,
        )
        assertEquals(CatalogSelectionUpdate(selectedId = "", suppressAutoSelect = true, cleared = true), emptyList)
    }

    @Test(timeout = 30_000)
    fun `shouldReconcileBookingHours waits for load and prefill but reconciles once hours are loaded or not awaiting prefill`() {
        assertFalse(shouldReconcileBookingHours(selectedProfessionalId = null, workingHoursLoaded = true, awaitingPrefillHours = false))
        assertFalse(shouldReconcileBookingHours(selectedProfessionalId = "p1", workingHoursLoaded = false, awaitingPrefillHours = false))
        assertFalse(shouldReconcileBookingHours(selectedProfessionalId = "p1", workingHoursLoaded = true, awaitingPrefillHours = true))
        assertTrue(shouldReconcileBookingHours(selectedProfessionalId = "p1", workingHoursLoaded = true, awaitingPrefillHours = false))
    }

    @Test(timeout = 30_000)
    fun `runAskOnScreenClearingSignature clears matching token on QUESTION_LOST_NOTICE or cancel and preserves newer token`() = runBlocking {
        // 1) FeedbackNotice(QUESTION_LOST_NOTICE) limpa o marcador correspondente e propaga o aviso.
        var token: String? = "p1:1:540:1080"
        val notice = assertThrows(FeedbackNotice::class.java) {
            runBlocking {
                runAskOnScreenClearingSignature(
                    askBlock = { throw FeedbackNotice(QUESTION_LOST_NOTICE) },
                    clearIfUnchanged = { if (token == "p1:1:540:1080") token = null },
                    mainDispatcher = Dispatchers.Unconfined,
                )
            }
        }
        assertEquals(QUESTION_LOST_NOTICE, notice.message)
        assertNull(token)

        // 2) Se um clique mais novo já substituiu o token, não apaga o token novo.
        token = "p1:2:600:1080"
        assertThrows(FeedbackNotice::class.java) {
            runBlocking {
                runAskOnScreenClearingSignature(
                    askBlock = { throw FeedbackNotice(QUESTION_LOST_NOTICE) },
                    clearIfUnchanged = { if (token == "p1:1:540:1080") token = null },
                    mainDispatcher = Dispatchers.Unconfined,
                )
            }
        }
        assertEquals("p1:2:600:1080", token)

        // 3) CancellationException direta também limpa apenas se o marcador continuar igual.
        token = "2:w1:p1:1:540:1080"
        assertThrows(CancellationException::class.java) {
            runBlocking {
                runAskOnScreenClearingSignature(
                    askBlock = { throw CancellationException("rotacionou") },
                    clearIfUnchanged = { if (token == "2:w1:p1:1:540:1080") token = null },
                    mainDispatcher = Dispatchers.Unconfined,
                )
            }
        }
        assertNull(token)

        // 4) Quando a pergunta foi exibida com sucesso, clearIfUnchanged não é chamado.
        var clearCalls = 0
        runAskOnScreenClearingSignature(
            askBlock = { },
            clearIfUnchanged = { clearCalls += 1 },
            mainDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(0, clearCalls)
    }

    @Test(timeout = 30_000)
    fun `runAskOnScreenClearingSignature preserves QUESTION_LOST_NOTICE when outer coroutine is cancelled across dispatchers`() = runBlocking {
        val token = AtomicReference<String?>("2:w1:p1:1:540:1080")
        val caught = AtomicReference<Throwable?>(null)
        val parentJob = SupervisorJob()
        val job = CoroutineScope(parentJob + Dispatchers.IO).launch {
            try {
                runAskOnScreenClearingSignature(
                    askBlock = {
                        parentJob.cancel()
                        throw FeedbackNotice(QUESTION_LOST_NOTICE)
                    },
                    clearIfUnchanged = {
                        token.compareAndSet("2:w1:p1:1:540:1080", null)
                    },
                    mainDispatcher = Dispatchers.Default,
                )
            } catch (error: Throwable) {
                caught.set(error)
                if (error is CancellationException) throw error
            }
        }
        job.join()
        val error = caught.get()
        assertTrue("esperava FeedbackNotice, recebeu: $error", error is FeedbackNotice)
        assertEquals(QUESTION_LOST_NOTICE, error?.message)
        assertNull(token.get())
    }
}
