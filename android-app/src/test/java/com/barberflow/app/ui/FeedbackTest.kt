package com.barberflow.app.ui

import androidx.compose.ui.semantics.LiveRegionMode
import com.barberflow.app.EXPORT_ERROR_MESSAGE
import com.barberflow.app.EXPORT_LIMIT_WARNING_MESSAGE
import com.barberflow.app.EXPORT_OUT_OF_MEMORY_MESSAGE
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.RESTORE_PREFERENCES_CLEANUP_NOTICE
import com.barberflow.app.ScheduleInputException
import com.barberflow.app.launchExportBackup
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
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Regras puras da faixa de aviso: tempo de permanência, liveRegion e classificação do `execute`. */
class FeedbackTest {
    @Test(timeout = 30_000) fun `feedbackAutoDismissMs dismisses SUCCESS after 4s and keeps WARNING and ERROR until dismissed`() {
        assertEquals(4_000L, feedbackAutoDismissMs(FeedbackKind.SUCCESS))
        assertNull(feedbackAutoDismissMs(FeedbackKind.WARNING))
        assertNull(feedbackAutoDismissMs(FeedbackKind.ERROR))
    }

    @Test(timeout = 30_000) fun `feedbackLiveRegion uses Polite for SUCCESS and WARNING and Assertive for ERROR`() {
        assertEquals(LiveRegionMode.Polite, feedbackLiveRegion(FeedbackKind.SUCCESS))
        assertEquals(LiveRegionMode.Polite, feedbackLiveRegion(FeedbackKind.WARNING))
        assertEquals(LiveRegionMode.Assertive, feedbackLiveRegion(FeedbackKind.ERROR))
    }

    @Test(timeout = 30_000) fun `parseFeedbackKind restores known values and falls back to SUCCESS`() {
        for (kind in FeedbackKind.entries) {
            assertEquals(kind, parseFeedbackKind(kind.name))
        }
        assertEquals(FeedbackKind.SUCCESS, parseFeedbackKind("DESCONHECIDO"))
    }

    @Test(timeout = 30_000) fun `execute shows FeedbackNotice message as WARNING`() = runBlocking {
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

    @Test(timeout = 30_000) fun `execute shows returned string as SUCCESS and propagates empty string to clear`() = runBlocking {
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

    @Test(timeout = 30_000) fun `execute keeps ScheduleInputException, IllegalArgumentException and generic errors as ERROR`() = runBlocking {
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

    @Test(timeout = 30_000) fun `execute does not turn CancellationException into feedback and resets busy`() = runBlocking {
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

    @Test(timeout = 30_000) fun `execute still shows the result when rotation cancels the screen before the finished action returns`() {
        val (shown, busyLog) = giraAntesDeTerminar("Salvo.")
        assertEquals(listOf("Salvo." to FeedbackKind.SUCCESS), shown)
        assertEquals(listOf(true, false), busyLog)
    }

    @Test(timeout = 30_000) fun `execute stays silent on rotation when the action finished without a message`() {
        val (shown, busyLog) = giraAntesDeTerminar("")
        assertTrue(shown.isEmpty())
        assertEquals(listOf(true, false), busyLog)
    }

    @Test(timeout = 30_000) fun `execute discards reentrant call while another action is in flight and accepts next after completion`() = runBlocking {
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

    @Test(timeout = 30_000) fun `runInsideOverlay routes failures to overlay callback and leaves host feedback empty`() = runBlocking {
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

    @Test(timeout = 30_000) fun `finishDespiteRotation still returns the result when the screen rotates while saving`() {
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

    @Test(timeout = 30_000) fun `restore preferences cleanup notice points to Conversas and Ligar o robo without obsolete copy`() {
        assertTrue(RESTORE_PREFERENCES_CLEANUP_NOTICE.contains("Instalação › Ligar o robô"))
        assertFalse(RESTORE_PREFERENCES_CLEANUP_NOTICE.contains("teste de mensagens", ignoreCase = true))
        assertFalse(RESTORE_PREFERENCES_CLEANUP_NOTICE.contains("Instalação › Funcionamento", ignoreCase = true))
    }

    @Test(timeout = 30_000) fun `updateScreenAfterSave runs update while active and skips without throwing when cancelled`() = runBlocking {
        var ranActive = false
        val activeResult = withContext(Dispatchers.IO) {
            updateScreenAfterSave(mainDispatcher = Dispatchers.Default) {
                ranActive = true
            }
        }
        assertTrue(activeResult)
        assertTrue(ranActive)

        val tela = Job()
        var ranCancelled = false
        var cancelledResult: Boolean? = null
        val job = CoroutineScope(coroutineContext + tela).launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                tela.cancel()
            }
            cancelledResult = updateScreenAfterSave(mainDispatcher = Dispatchers.Default) {
                ranCancelled = true
            }
        }
        job.join()
        assertEquals(false, cancelledResult)
        assertFalse(ranCancelled)
    }

    @Test(timeout = 30_000) fun `execute with updateScreenAfterSave delivers success and FeedbackNotice after rotation`() = runBlocking {
        // 1) Texto de sucesso sobrevive ao giro quando a limpeza da tela usa updateScreenAfterSave.
        val shownSuccess = mutableListOf<Pair<String, FeedbackKind>>()
        val busySuccess = mutableListOf<Boolean>()
        val gravandoSuccess = CompletableDeferred<Unit>()
        val soltarSuccess = CountDownLatch(1)
        var limpouTelaSuccess = false
        val telaSuccess = Job()
        val executeSuccess = operationalExecute(
            scope = CoroutineScope(coroutineContext + telaSuccess),
            dispatcher = Dispatchers.IO,
            onBusyChange = { busySuccess += it },
            onFeedback = { text, kind -> shownSuccess += text to kind },
        )
        executeSuccess {
            withContext(NonCancellable) {
                gravandoSuccess.complete(Unit)
                check(soltarSuccess.await(10, TimeUnit.SECONDS)) { "a tela não foi cancelada" }
            }
            updateScreenAfterSave(mainDispatcher = Dispatchers.Default) {
                limpouTelaSuccess = true
            }
            "Agendamento salvo."
        }
        gravandoSuccess.await()
        telaSuccess.cancel()
        soltarSuccess.countDown()
        telaSuccess.join()
        assertFalse(limpouTelaSuccess)
        assertEquals(listOf("Agendamento salvo." to FeedbackKind.SUCCESS), shownSuccess)
        assertEquals(listOf(true, false), busySuccess)

        // 2) Ressalva (FeedbackNotice) lançada depois da limpeza também sobrevive ao giro.
        val shownNotice = mutableListOf<Pair<String, FeedbackKind>>()
        val busyNotice = mutableListOf<Boolean>()
        val gravandoNotice = CompletableDeferred<Unit>()
        val soltarNotice = CountDownLatch(1)
        var limpouTelaNotice = false
        val telaNotice = Job()
        val executeNotice = operationalExecute(
            scope = CoroutineScope(coroutineContext + telaNotice),
            dispatcher = Dispatchers.IO,
            onBusyChange = { busyNotice += it },
            onFeedback = { text, kind -> shownNotice += text to kind },
        )
        executeNotice {
            withContext(NonCancellable) {
                gravandoNotice.complete(Unit)
                check(soltarNotice.await(10, TimeUnit.SECONDS)) { "a tela não foi cancelada" }
            }
            updateScreenAfterSave(mainDispatcher = Dispatchers.Default) {
                limpouTelaNotice = true
            }
            throw FeedbackNotice("Bloqueio salvo. Confira os agendamentos já marcados.")
        }
        gravandoNotice.await()
        telaNotice.cancel()
        soltarNotice.countDown()
        telaNotice.join()
        assertFalse(limpouTelaNotice)
        assertEquals(
            listOf("Bloqueio salvo. Confira os agendamentos já marcados." to FeedbackKind.WARNING),
            shownNotice,
        )
        assertEquals(listOf(true, false), busyNotice)
    }

    @Test(timeout = 30_000) fun `cancelling before saving stays silent without running save or screen update`() = runBlocking {
        val shown = mutableListOf<Pair<String, FeedbackKind>>()
        val busyLog = mutableListOf<Boolean>()
        val entrou = CompletableDeferred<Unit>()
        val esperaAntesDeGravar = CompletableDeferred<Unit>()
        var gravou = false
        var limpouTela = false
        val tela = Job()
        val execute = operationalExecute(
            scope = CoroutineScope(coroutineContext + tela),
            dispatcher = Dispatchers.IO,
            onBusyChange = { busyLog += it },
            onFeedback = { text, kind -> shown += text to kind },
        )
        execute {
            entrou.complete(Unit)
            esperaAntesDeGravar.await()
            withContext(NonCancellable) {
                gravou = true
            }
            updateScreenAfterSave(mainDispatcher = Dispatchers.Default) {
                limpouTela = true
            }
            "Agendamento salvo."
        }
        entrou.await()
        tela.cancel()
        tela.join()
        assertFalse("cancelamento antes de gravar não pode gravar", gravou)
        assertFalse("cancelamento antes de gravar não pode limpar a tela", limpouTela)
        assertTrue("cancelamento antes de gravar não pode mostrar aviso; mostrou: $shown", shown.isEmpty())
        assertEquals(listOf(true, false), busyLog)
    }

    @Test(timeout = 30_000) fun `runInsideOverlay rethrows FeedbackNotice and Exception to host when rotation cancels before overlay receives error`() = runBlocking {
        // 1) Recusa (FeedbackNotice) após giro chega ao host como WARNING, sem acionar a folha descartada.
        val shownNotice = mutableListOf<Pair<String, FeedbackKind>>()
        val busyNotice = mutableListOf<Boolean>()
        val overlayNoticeErrors = mutableListOf<String>()
        val gravandoNotice = CompletableDeferred<Unit>()
        val soltarNotice = CountDownLatch(1)
        val telaNotice = Job()
        val executeNotice = operationalExecute(
            scope = CoroutineScope(coroutineContext + telaNotice),
            dispatcher = Dispatchers.IO,
            onBusyChange = { busyNotice += it },
            onFeedback = { text, kind -> shownNotice += text to kind },
        )
        executeNotice {
            runInsideOverlay(
                onError = { overlayNoticeErrors += it },
                mainDispatcher = Dispatchers.Default,
            ) {
                finishDespiteRotation {
                    gravandoNotice.complete(Unit)
                    check(soltarNotice.await(10, TimeUnit.SECONDS)) { "a tela não foi cancelada" }
                    throw FeedbackNotice("Já existe um serviço com esse nome.")
                }
            }
        }
        gravandoNotice.await()
        telaNotice.cancel()
        soltarNotice.countDown()
        telaNotice.join()
        assertTrue("folha descartada não deve receber o erro", overlayNoticeErrors.isEmpty())
        assertEquals(listOf("Já existe um serviço com esse nome." to FeedbackKind.WARNING), shownNotice)
        assertEquals(listOf(true, false), busyNotice)

        // 2) Erro genérico após giro chega ao host como ERROR, sem acionar a folha descartada.
        val shownError = mutableListOf<Pair<String, FeedbackKind>>()
        val busyError = mutableListOf<Boolean>()
        val overlayGenericErrors = mutableListOf<String>()
        val gravandoError = CompletableDeferred<Unit>()
        val soltarError = CountDownLatch(1)
        val telaError = Job()
        val executeError = operationalExecute(
            scope = CoroutineScope(coroutineContext + telaError),
            dispatcher = Dispatchers.IO,
            onBusyChange = { busyError += it },
            onFeedback = { text, kind -> shownError += text to kind },
        )
        executeError {
            runInsideOverlay(
                onError = { overlayGenericErrors += it },
                mainDispatcher = Dispatchers.Default,
            ) {
                finishDespiteRotation {
                    gravandoError.complete(Unit)
                    check(soltarError.await(10, TimeUnit.SECONDS)) { "a tela não foi cancelada" }
                    throw IllegalStateException("falha de disco")
                }
            }
        }
        gravandoError.await()
        telaError.cancel()
        soltarError.countDown()
        telaError.join()
        assertTrue("folha descartada não deve receber o erro", overlayGenericErrors.isEmpty())
        assertEquals(
            listOf("Não foi possível salvar. Seus dados anteriores foram preservados." to FeedbackKind.ERROR),
            shownError,
        )
        assertEquals(listOf(true, false), busyError)

        // 3) Cancelamento antes de qualquer resposta continua calado.
        val shownCancelled = mutableListOf<Pair<String, FeedbackKind>>()
        val busyCancelled = mutableListOf<Boolean>()
        val overlayCancelledErrors = mutableListOf<String>()
        val entrou = CompletableDeferred<Unit>()
        val aguarda = CompletableDeferred<Unit>()
        val telaCancelled = Job()
        val executeCancelled = operationalExecute(
            scope = CoroutineScope(coroutineContext + telaCancelled),
            dispatcher = Dispatchers.IO,
            onBusyChange = { busyCancelled += it },
            onFeedback = { text, kind -> shownCancelled += text to kind },
        )
        executeCancelled {
            runInsideOverlay(
                onError = { overlayCancelledErrors += it },
                mainDispatcher = Dispatchers.Default,
            ) {
                entrou.complete(Unit)
                aguarda.await()
                "Serviço salvo."
            }
        }
        entrou.await()
        telaCancelled.cancel()
        telaCancelled.join()
        assertTrue(overlayCancelledErrors.isEmpty())
        assertTrue("cancelamento antes de resposta não pode mostrar aviso", shownCancelled.isEmpty())
        assertEquals(listOf(true, false), busyCancelled)
    }

    @Test(timeout = 30_000) fun `runInsideOverlay does not duplicate to host when overlay already received error before cancellation`() = runBlocking {
        val shown = mutableListOf<Pair<String, FeedbackKind>>()
        val busyLog = mutableListOf<Boolean>()
        val overlayErrors = mutableListOf<String>()
        val tela = Job()
        val execute = operationalExecute(
            scope = CoroutineScope(coroutineContext + tela),
            dispatcher = Dispatchers.IO,
            onBusyChange = { busyLog += it },
            onFeedback = { text, kind -> shown += text to kind },
        )
        execute {
            runInsideOverlay(
                onError = { message ->
                    overlayErrors += message
                    // Simula cancelamento na fronteira logo após a folha já ter recebido o erro.
                    tela.cancel()
                },
                mainDispatcher = Dispatchers.Default,
            ) {
                throw FeedbackNotice("Já existe um serviço com esse nome.")
            }
        }
        tela.join()
        assertEquals(listOf("Já existe um serviço com esse nome."), overlayErrors)
        assertTrue("erro já entregue à folha não pode duplicar no host; mostrou: $shown", shown.isEmpty())
        assertEquals(listOf(true, false), busyLog)
    }

    @Test(timeout = 30_000) fun `runInsideOverlay rethrows FeedbackNotice and Exception without invoking onError when isActive is false`() = runBlocking {
        val shown = mutableListOf<Pair<String, FeedbackKind>>()
        val overlayErrors = mutableListOf<String>()

        coroutineScope {
            val execute = operationalExecute(
                scope = this,
                dispatcher = Dispatchers.Unconfined,
                onBusyChange = {},
                onFeedback = { text, kind -> shown += text to kind },
            )
            execute {
                runInsideOverlay(
                    onError = { overlayErrors += it },
                    mainDispatcher = Dispatchers.Unconfined,
                    isActive = { false },
                ) {
                    throw FeedbackNotice("Este cliente foi apagado.")
                }
            }
        }
        coroutineScope {
            val execute = operationalExecute(
                scope = this,
                dispatcher = Dispatchers.Unconfined,
                onBusyChange = {},
                onFeedback = { text, kind -> shown += text to kind },
            )
            execute {
                runInsideOverlay(
                    onError = { overlayErrors += it },
                    mainDispatcher = Dispatchers.Unconfined,
                    isActive = { false },
                ) {
                    throw IllegalStateException("falha de disco")
                }
            }
        }

        assertTrue("folha desmontada não pode receber o erro", overlayErrors.isEmpty())
        assertEquals(
            listOf(
                "Este cliente foi apagado." to FeedbackKind.WARNING,
                "Não foi possível salvar. Seus dados anteriores foram preservados." to FeedbackKind.ERROR,
            ),
            shown,
        )
    }

    @Test(timeout = 30_000) fun `updateScreenAfterSave returns false without running update when isActive is false`() = runBlocking {
        var ran = false
        val updated = withContext(Dispatchers.IO) {
            updateScreenAfterSave(
                mainDispatcher = Dispatchers.Default,
                isActive = { false },
            ) {
                ran = true
            }
        }
        assertFalse(updated)
        assertFalse(ran)
    }

    @Test(timeout = 30_000) fun `launchExportBackup preserves success, limit warning and failures across rotation and stays silent on pre-commit cancel`() = runBlocking {
        // 1) Rotação durante exportação com supportsRestore = true -> entrega SUCCESS pendente sem subir failureSeq.
        val okState = OperationalExecutionState()
        val okToken = Any()
        val okShown = mutableListOf<Pair<String, FeedbackKind>>()
        okState.attach(okToken) { msg, kind -> okShown += msg to kind }
        val okStarted = CompletableDeferred<Unit>()
        val okRelease = CompletableDeferred<Unit>()
        val okJob = Job()
        launchExportBackup(
            scope = CoroutineScope(coroutineContext + okJob),
            executionState = okState,
            compositionToken = okToken,
            onBusyOverlap = { error("não deveria colidir") },
        ) { onWriteCommitted ->
            withContext(Dispatchers.IO + NonCancellable) {
                okStarted.complete(Unit)
                okRelease.await()
                onWriteCommitted(true)
                true
            }
        }
        okStarted.await()
        okState.detach(okToken)
        okJob.cancel()
        okRelease.complete(Unit)
        okJob.join()
        assertFalse(okState.busy)
        assertTrue(okShown.isEmpty())
        assertEquals(0, okState.failureSeq)
        assertEquals(
            "Dados exportados no arquivo escolhido." to FeedbackKind.SUCCESS,
            okState.consumePendingFeedback(),
        )

        // 2) Rotação com CancellationException pós-escrita e supportsRestore = false (> 25 MB / > 60 mil) -> entrega WARNING uma única vez.
        val warnState = OperationalExecutionState()
        val warnToken = Any()
        val warnShown = mutableListOf<Pair<String, FeedbackKind>>()
        warnState.attach(warnToken) { msg, kind -> warnShown += msg to kind }
        val warnJob = Job()
        launchExportBackup(
            scope = CoroutineScope(coroutineContext + warnJob),
            executionState = warnState,
            compositionToken = warnToken,
            onBusyOverlap = { error("não deveria colidir") },
        ) { onWriteCommitted ->
            warnState.detach(warnToken)
            onWriteCommitted(false)
            throw CancellationException("retomada cancelada pela rotação")
        }
        warnJob.complete()
        warnJob.join()
        assertFalse(warnState.busy)
        assertTrue(warnShown.isEmpty())
        assertEquals(
            EXPORT_LIMIT_WARNING_MESSAGE to FeedbackKind.WARNING,
            warnState.consumePendingFeedback(),
        )
        assertNull("não pode duplicar aviso pendente", warnState.consumePendingFeedback())

        // 3) Rotação com IOException ou OutOfMemoryError -> entrega ERROR pendente correspondente.
        for ((failure, expectedMessage) in listOf(
            IOException("disco cheio") to EXPORT_ERROR_MESSAGE,
            OutOfMemoryError("sem memoria") to EXPORT_OUT_OF_MEMORY_MESSAGE,
        )) {
            val errState = OperationalExecutionState()
            val errToken = Any()
            val errJob = Job()
            launchExportBackup(
                scope = CoroutineScope(coroutineContext + errJob),
                executionState = errState,
                compositionToken = errToken,
                onBusyOverlap = { error("não deveria colidir") },
            ) {
                errState.detach(errToken)
                errJob.cancel()
                throw failure
            }
            errJob.join()
            assertFalse(errState.busy)
            assertEquals(expectedMessage to FeedbackKind.ERROR, errState.consumePendingFeedback())
        }

        // 4) Cancelamento antes de concluir escrita (onWriteCommitted não chamado) -> sem feedback e sobe failureSeq.
        val cancelState = OperationalExecutionState()
        val cancelToken = Any()
        val cancelStarted = CompletableDeferred<Unit>()
        val cancelRelease = CompletableDeferred<Unit>()
        val cancelJob = Job()
        launchExportBackup(
            scope = CoroutineScope(coroutineContext + cancelJob),
            executionState = cancelState,
            compositionToken = cancelToken,
            onBusyOverlap = { error("não deveria colidir") },
        ) {
            cancelStarted.complete(Unit)
            cancelRelease.await()
            true
        }
        cancelStarted.await()
        cancelState.detach(cancelToken)
        cancelJob.cancel()
        cancelJob.join()
        assertFalse(cancelState.busy)
        assertNull(cancelState.consumePendingFeedback())
        assertEquals(1, cancelState.failureSeq)
    }
}
