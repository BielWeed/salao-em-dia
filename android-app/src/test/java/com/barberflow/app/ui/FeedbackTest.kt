package com.barberflow.app.ui

import androidx.compose.ui.semantics.LiveRegionMode
import com.barberflow.app.RESTORE_PREFERENCES_CLEANUP_NOTICE
import com.barberflow.app.ScheduleInputException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Regras puras da faixa de aviso: tempo de permanência, liveRegion e classificação do `execute`. */
class FeedbackTest {
    @Test fun `feedbackAutoDismissMs dismisses SUCCESS after 4s and keeps WARNING and ERROR until dismissed`() {
        assertEquals(4_000L, feedbackAutoDismissMs(FeedbackKind.SUCCESS))
        assertNull(feedbackAutoDismissMs(FeedbackKind.WARNING))
        assertNull(feedbackAutoDismissMs(FeedbackKind.ERROR))
    }

    @Test fun `feedbackLiveRegion uses Polite for SUCCESS and WARNING and Assertive for ERROR`() {
        assertEquals(LiveRegionMode.Polite, feedbackLiveRegion(FeedbackKind.SUCCESS))
        assertEquals(LiveRegionMode.Polite, feedbackLiveRegion(FeedbackKind.WARNING))
        assertEquals(LiveRegionMode.Assertive, feedbackLiveRegion(FeedbackKind.ERROR))
    }

    @Test fun `parseFeedbackKind restores known values and falls back to SUCCESS`() {
        for (kind in FeedbackKind.entries) {
            assertEquals(kind, parseFeedbackKind(kind.name))
        }
        assertEquals(FeedbackKind.SUCCESS, parseFeedbackKind("DESCONHECIDO"))
    }

    @Test fun `execute shows FeedbackNotice message as WARNING`() = runBlocking {
        val busyLog = mutableListOf<Boolean>()
        val shown = mutableListOf<Pair<String, FeedbackKind>>()
        coroutineScope {
            val execute = operationalExecute(
                scope = this,
                dispatcher = Dispatchers.Unconfined,
                onBusyChange = { busyLog += it },
                onFeedback = { text, kind -> shown += text to kind },
            )
            execute { throw FeedbackNotice("x") }
        }
        assertEquals(listOf("x" to FeedbackKind.WARNING), shown)
        assertEquals(listOf(true, false), busyLog)
    }

    @Test fun `execute shows returned string as SUCCESS and propagates empty string to clear`() = runBlocking {
        val shown = mutableListOf<Pair<String, FeedbackKind>>()
        coroutineScope {
            val execute = operationalExecute(
                scope = this,
                dispatcher = Dispatchers.Unconfined,
                onBusyChange = {},
                onFeedback = { text, kind -> shown += text to kind },
            )
            execute { "Salvo." }
        }
        coroutineScope {
            val execute = operationalExecute(
                scope = this,
                dispatcher = Dispatchers.Unconfined,
                onBusyChange = {},
                onFeedback = { text, kind -> shown += text to kind },
            )
            execute { "" }
        }
        assertEquals(listOf("Salvo." to FeedbackKind.SUCCESS, "" to FeedbackKind.SUCCESS), shown)
    }

    @Test fun `execute keeps ScheduleInputException, IllegalArgumentException and generic errors as ERROR`() = runBlocking {
        val shown = mutableListOf<Pair<String, FeedbackKind>>()
        for (failure in listOf(
            ScheduleInputException("Horário inválido."),
            IllegalArgumentException("bad"),
            IllegalStateException("boom"),
        )) {
            val busyLog = mutableListOf<Boolean>()
            coroutineScope {
                val execute = operationalExecute(
                    scope = this,
                    dispatcher = Dispatchers.Unconfined,
                    onBusyChange = { busyLog += it },
                    onFeedback = { text, kind -> shown += text to kind },
                )
                execute { throw failure }
            }
            assertEquals("busy precisa voltar a falso após ${failure::class.simpleName}", listOf(true, false), busyLog)
        }
        assertEquals(
            listOf(
                "Horário inválido." to FeedbackKind.ERROR,
                "Confira os campos: valores ou intervalo inválidos." to FeedbackKind.ERROR,
                "Não foi possível salvar. Seus dados anteriores foram preservados." to FeedbackKind.ERROR,
            ),
            shown,
        )
    }

    @Test fun `execute does not turn CancellationException into feedback and resets busy`() = runBlocking {
        val busyLog = mutableListOf<Boolean>()
        val shown = mutableListOf<Pair<String, FeedbackKind>>()
        coroutineScope {
            val execute = operationalExecute(
                scope = this,
                dispatcher = Dispatchers.Unconfined,
                onBusyChange = { busyLog += it },
                onFeedback = { text, kind -> shown += text to kind },
            )
            execute { throw CancellationException("cancelled") }
        }
        assertTrue(shown.isEmpty())
        assertEquals(listOf(true, false), busyLog)
    }

    /** Cancela quem pediu (o giro) com o bloco já rodando; ele termina depois, sem nenhuma suspensão que perceba o cancelamento. */
    private fun giraAntesDeTerminar(resultado: String): Pair<List<Pair<String, FeedbackKind>>, List<Boolean>> = runBlocking {
        val shown = mutableListOf<Pair<String, FeedbackKind>>()
        val busyLog = mutableListOf<Boolean>()
        val comecou = CompletableDeferred<Unit>()
        val podeTerminar = CountDownLatch(1)
        val tela = Job()
        val execute = operationalExecute(
            scope = CoroutineScope(coroutineContext + tela),
            dispatcher = Dispatchers.IO,
            onBusyChange = { busyLog += it },
            onFeedback = { text, kind -> shown += text to kind },
        )
        execute {
            comecou.complete(Unit)
            check(podeTerminar.await(10, TimeUnit.SECONDS)) { "a tela não foi cancelada" }
            resultado
        }
        comecou.await()
        tela.cancel()
        podeTerminar.countDown()
        tela.join()
        shown to busyLog
    }

    @Test fun `execute still shows the result when rotation cancels the screen before the finished action returns`() {
        val (shown, busyLog) = giraAntesDeTerminar("Salvo.")
        assertEquals(listOf("Salvo." to FeedbackKind.SUCCESS), shown)
        assertEquals(listOf(true, false), busyLog)
    }

    @Test fun `execute stays silent on rotation when the action finished without a message`() {
        val (shown, busyLog) = giraAntesDeTerminar("")
        assertTrue(shown.isEmpty())
        assertEquals(listOf(true, false), busyLog)
    }

    @Test fun `execute discards reentrant call while another action is in flight and accepts next after completion`() = runBlocking {
        val gate = CompletableDeferred<String>()
        val busyLog = mutableListOf<Boolean>()
        val shown = mutableListOf<Pair<String, FeedbackKind>>()
        var runs = 0

        coroutineScope {
            val execute = operationalExecute(
                scope = this,
                dispatcher = Dispatchers.Unconfined,
                onBusyChange = { busyLog += it },
                onFeedback = { text, kind -> shown += text to kind },
            )
            execute {
                runs++
                gate.await()
            }
            // Segunda chamada imediata (toque duplo): deve ser descartada sem rodar o bloco nem apagar o aviso.
            execute {
                runs++
                ""
            }
            // launch only starts the first block on the next turn of the event loop.
            kotlinx.coroutines.yield()
            assertEquals("segunda chamada não pode reentrar enquanto a primeira está em andamento", 1, runs)
            assertEquals(listOf(true), busyLog)

            gate.complete("Agendamento salvo.")
        }

        assertEquals(1, runs)
        assertEquals(listOf("Agendamento salvo." to FeedbackKind.SUCCESS), shown)
        assertEquals(listOf(true, false), busyLog)

        // Depois de terminar, uma nova chamada volta a ser aceita.
        coroutineScope {
            val sharedLock = AtomicBoolean(false)
            val first = operationalExecute(
                scope = this,
                dispatcher = Dispatchers.Unconfined,
                onBusyChange = {},
                onFeedback = { text, kind -> shown += text to kind },
                inFlight = sharedLock,
            )
            val second = operationalExecute(
                scope = this,
                dispatcher = Dispatchers.Unconfined,
                onBusyChange = {},
                onFeedback = { text, kind -> shown += text to kind },
                inFlight = sharedLock,
            )
            val secondGate = CompletableDeferred<String>()
            var sharedRuns = 0
            first {
                sharedRuns++
                secondGate.await()
            }
            // Simula recomposição gerando outro lambda com a mesma trava compartilhada.
            second {
                sharedRuns++
                "Duplicado."
            }
            // The launched action only starts when this coroutine yields: give it the turn first.
            repeat(10) { if (sharedRuns == 0) kotlinx.coroutines.yield() }
            assertEquals(1, sharedRuns)
            secondGate.complete("Cliente salvo.")
        }
        assertEquals(
            listOf(
                "Agendamento salvo." to FeedbackKind.SUCCESS,
                "Cliente salvo." to FeedbackKind.SUCCESS,
            ),
            shown,
        )
    }

    @Test fun `runInsideOverlay routes failures to overlay callback and leaves host feedback empty`() = runBlocking {
        val overlayErrors = mutableListOf<String>()

        val success = runInsideOverlay(
            onError = { overlayErrors += it },
            mainDispatcher = Dispatchers.Unconfined,
        ) {
            "Serviço salvo."
        }
        assertEquals("Serviço salvo.", success)
        assertTrue(overlayErrors.isEmpty())

        val onScheduleError = runInsideOverlay(
            onError = { overlayErrors += it },
            mainDispatcher = Dispatchers.Unconfined,
        ) {
            throw ScheduleInputException("Horário inválido.")
        }
        assertEquals("", onScheduleError)

        val onNotice = runInsideOverlay(
            onError = { overlayErrors += it },
            mainDispatcher = Dispatchers.Unconfined,
        ) {
            throw FeedbackNotice("Aviso interno.")
        }
        assertEquals("", onNotice)

        val onGenericError = runInsideOverlay(
            onError = { overlayErrors += it },
            mainDispatcher = Dispatchers.Unconfined,
        ) {
            throw IllegalStateException("disk full")
        }
        assertEquals("", onGenericError)

        assertEquals(
            listOf(
                "Horário inválido.",
                "Aviso interno.",
                "Não foi possível salvar. Seus dados anteriores foram preservados.",
            ),
            overlayErrors,
        )

        var cancelled = false
        try {
            runInsideOverlay(
                onError = { overlayErrors += it },
                mainDispatcher = Dispatchers.Unconfined,
            ) {
                throw CancellationException("cancel")
            }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException deve ser relançada", cancelled)
        assertEquals(3, overlayErrors.size)
    }

    /** Gira (cancela quem chamou) durante a gravação, com um filho ainda encerrando, como o `withTransaction` do Room deixa. */
    private fun resultadoAposGirar(gravar: suspend (suspend () -> String) -> String): String? = runBlocking {
        val gravando = CompletableDeferred<Unit>()
        val podeTerminar = CompletableDeferred<Unit>()
        val filhoTermina = CompletableDeferred<Unit>()
        var recebido: String? = null
        val tela = launch(Dispatchers.Default) {
            recebido = try {
                gravar {
                    CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) { filhoTermina.await() }
                    gravando.complete(Unit)
                    podeTerminar.await()
                    "salvo com aviso"
                }
            } catch (notice: FeedbackNotice) {
                "recusa: ${notice.message}"
            }
        }
        gravando.await()
        tela.cancel()
        podeTerminar.complete(Unit)
        // O bloco precisa acabar antes do filho; folga larga para a máquina do CI ocupada.
        delay(1_000)
        filhoTermina.complete(Unit)
        tela.join()
        recebido
    }

    @Test fun `finishDespiteRotation still returns the result when the screen rotates while saving`() {
        assertNull(
            "controle: sem a ajuda o resultado se perde; se isto mudar, finishDespiteRotation pode sair",
            resultadoAposGirar { gravacao -> withContext(NonCancellable) { gravacao() } },
        )
        assertEquals("salvo com aviso", resultadoAposGirar { gravacao -> finishDespiteRotation { gravacao() } })
        assertEquals(
            "recusa: não deu",
            resultadoAposGirar { gravacao ->
                finishDespiteRotation {
                    gravacao()
                    throw FeedbackNotice("não deu")
                }
            },
        )
    }

    @Test fun `restore preferences cleanup notice points to Conversas and Ligar o robo without obsolete copy`() {
        assertTrue(RESTORE_PREFERENCES_CLEANUP_NOTICE.contains("Instalação › Ligar o robô"))
        assertFalse(RESTORE_PREFERENCES_CLEANUP_NOTICE.contains("teste de mensagens", ignoreCase = true))
        assertFalse(RESTORE_PREFERENCES_CLEANUP_NOTICE.contains("Instalação › Funcionamento", ignoreCase = true))
    }
}
