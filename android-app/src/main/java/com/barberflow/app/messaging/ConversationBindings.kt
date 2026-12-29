package com.barberflow.app.messaging

import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.bloquearAoMudarRotulo
import com.barberflow.app.contatos.contactDisplayName
import com.barberflow.app.contatos.devolvidaEventKey
import com.barberflow.app.contatos.ehConversaReconhecivel
import com.barberflow.app.contatos.gravarEscolhaDoDono
import com.barberflow.app.contatos.isContactPreBlock
import com.barberflow.app.contatos.isReadableDisplayName
import com.barberflow.app.contatos.lerAgendaParaReconhecer
import com.barberflow.app.contatos.reconhecerNaPrimeiraMensagem
import com.barberflow.app.contatos.separadaEventKey
import com.barberflow.app.contatos.soltaEventKey
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxSend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import androidx.room.withTransaction
import java.util.IdentityHashMap
import java.util.WeakHashMap

typealias ConversationBinding = com.barberflow.app.data.MessagingBindingEntity

/**
 * Anexa [error] na raiz da cadeia de clones de mesma classe gerada pelo stack-trace recovery de
 * `kotlinx.coroutines`, evitando que um `withContext` externo descarte o clone intermediário e
 * o `suppressed` anexado a ele (além de proteger contra ciclos e auto-supressão).
 */
internal fun addSuppressedToSameClassRoot(cancellation: Throwable, error: Throwable) {
    val seen = IdentityHashMap<Throwable, Boolean>()
    var target: Throwable = cancellation
    seen[target] = true
    while (true) {
        val next = target.cause ?: break
        if (next.javaClass !== target.javaClass || seen.containsKey(next)) break
        seen[next] = true
        target = next
    }
    if (!seen.containsKey(error)) {
        target.addSuppressed(error)
    }
}

/** Pausa por conversa (fala do dono ou limite/anti-loop) expira sozinha 1 hora depois. */
internal const val PAUSE_AUTO_RESUME_MS = OperationalEventAge.OWN_OBSERVABLE_MS
private val WA_CONVERSATION_ID = Regex("wa:[0-9a-f]{64}")

/** Verdadeiro quando o robô desistiu na 3ª mensagem não entendida (espera em HUMAN de 1 hora, com `paused = false`). */
internal fun isLoopBreakerHumanWait(
    binding: ConversationBinding,
    session: ConversationSessionEntity?,
): Boolean =
    !binding.paused &&
        binding.pausedAt > 0L &&
        binding.invalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT &&
        session?.step == "HUMAN"

/** Verdadeiro quando o pedido de barbeiro ainda sem resposta foi pausado por limite (nunca expira sozinho). */
internal fun isUnansweredHumanLimitPause(
    binding: ConversationBinding,
    session: ConversationSessionEntity?,
): Boolean =
    binding.paused &&
        session?.step == "HUMAN" &&
        binding.invalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT

/** Verdadeiro quando a pausa desta conversa já passou de 1 hora e pode voltar sozinha ao robô (`pausedAt = 0` ou pedido de barbeiro sem resposta pausado por limite nunca expiram). */
internal fun pauseExpired(
    binding: ConversationBinding,
    now: Long,
    session: ConversationSessionEntity? = null,
): Boolean =
    !binding.blocked &&
        binding.pausedAt > 0L &&
        now >= binding.pausedAt &&
        now - binding.pausedAt >= PAUSE_AUTO_RESUME_MS &&
        ((binding.paused && !isUnansweredHumanLimitPause(binding, session)) || isLoopBreakerHumanWait(binding, session))

internal const val CLIENT_LINKED_ELSEWHERE_MESSAGE =
    "Esse cliente já tem outra conversa ligada a ele, e o robô não assume duas: uma pessoa veria o horário da outra. Abra o cliente, toque em Corrigir e em \"Separar de …\" na conversa que não é dele."

/** Por que "Devolver ao robô" fez ou não fez efeito (ver [ConversationBindings.returnToRobot]). */
enum class ReturnToRobotResult {
    RETURNED,

    /** Cliente ligado a outra conversa: o robô não pode assumir (um veria o horário do outro). Nada mudou. */
    CLIENT_LINKED_ELSEWHERE,

    /** Só no caminho seguro: a conversa não está mais em pedido de atendente (já devolvida, bloqueada, pausada pelo dono sem pedido, ou não existe). Nada mudou. */
    NOT_WAITING,

    /** Restaurar cópia ou apagar dados está em andamento. Nada mudou. */
    MAINTENANCE,

    FAILED,
}

/**
 * Tracks WhatsApp Business conversations, operator overrides (pause/relink) and block list.
 *
 * [onLeftWaiting] é chamado (fora da transação) quando uma conversa deixa de esperar o barbeiro por uma ação do dono
 * (devolver, bloquear, separar, trocar ou desligar o cliente, responder depois que o robô não entendeu, ou o bloqueio pelo nome novo em [observe]): quem monta a tela usa isso para tirar o aviso do celular.
 *
 * [onLabelBlockedConfirmations] é chamado (fora da transação, só depois de gravar) quando o bloqueio pelo nome novo
 * ([observe]) ou uma ação do dono ([returnToRobot]/[resume], [relink], [separate], [block]) cancela confirmações de horário
 * que estavam `PENDING` na fila: recebe o `clientId` que a conversa tinha e as linhas lidas antes do cancelamento.
 */
class ConversationBindings(
    private val db: AppDatabase,
    private val onLeftWaiting: (String) -> Unit = {},
    private val onLabelBlockedConfirmations: suspend (clientId: String?, confirmations: List<OutboxEntity>) -> Unit = { _, _ -> },
) {
    private data class CancelledConfirmations(
        val clientId: String? = null,
        val confirmations: List<OutboxEntity> = emptyList(),
    )

    private data class ObserveOutcome(
        val blockedByLabel: Boolean = false,
        val clientId: String? = null,
        val cancelledConfirmations: List<OutboxEntity> = emptyList(),
        val ranHeavyPrunes: Boolean = false,
    )

    private suspend fun notifyCancelledConfirmations(clientId: String?, confirmations: List<OutboxEntity>) {
        if (confirmations.isEmpty()) return
        // O cancelamento já foi gravado no banco: o aviso precisa sair mesmo se a tela girar ou fechar logo em seguida.
        var vmError: VirtualMachineError? = null
        withContext(NonCancellable) {
            try {
                onLabelBlockedConfirmations(clientId, confirmations)
            } catch (vm: VirtualMachineError) {
                vmError = vm
            }
        }
        val fatal = vmError
        if (fatal != null) throw fatal
    }

    /**
     * Garante que efeitos pós-commit (`markPruned`, [onLeftWaiting], [notifyCancelledConfirmations]) rodem
     * sob [NonCancellable] mesmo se a corrotina for cancelada ao sair de `db.withTransaction` (depois do
     * commit SQLite), sem envolver a própria transação em [NonCancellable] (preservando timeouts de I/O).
     *
     * Como `ready = true` só roda na última linha síncrona de `block` (sem ponto de suspensão antes de
     * `setTransactionSuccessful`/`endTransaction`) e a recuperação captura apenas [CancellationException],
     * rollback ou falha SQLite no commit nunca disparam [postCommit]. Essa garantia contra rollback só vale
     * fora de transação externa (`TransactionElement` ausente); em uso aninhado, os chamadores devem apenas
     * coletar em lista local ou usar no-op. Se houve cancelamento pós-commit, [postCommit] conclui (eventual
     * falha vira suprimida para não mascarar o cancelamento) e a exceção original é relançada ao chamador.
     */
    private suspend fun <T> runCommittedTransaction(
        needsPostCommit: (T) -> Boolean,
        postCommit: suspend (T) -> Unit,
        block: suspend () -> T,
    ): T {
        var ready = false
        var committedValue: T? = null
        var primaryCancellation: CancellationException? = null
        val result = try {
            db.withTransaction {
                val value = block()
                committedValue = value
                ready = true
                value
            }
        } catch (cancelled: CancellationException) {
            primaryCancellation = cancelled
            if (!ready) throw cancelled
            @Suppress("UNCHECKED_CAST")
            committedValue as T
        }
        if (ready && needsPostCommit(result)) {
            val vmError: VirtualMachineError? = if (primaryCancellation != null) {
                withContext(NonCancellable) {
                    try {
                        postCommit(result)
                        null
                    } catch (vm: VirtualMachineError) {
                        vm
                    } catch (postError: Throwable) {
                        addSuppressedToSameClassRoot(primaryCancellation, postError)
                        null
                    }
                }
            } else {
                withContext(NonCancellable) {
                    try {
                        postCommit(result)
                        null
                    } catch (vm: VirtualMachineError) {
                        vm
                    }
                }
            }
            if (vmError != null) throw vmError
        }
        if (primaryCancellation != null) throw primaryCancellation
        return result
    }

    suspend fun observe(id: String, label: String, now: Long) {
        // A agenda do celular (se o reconhecimento ou a mudança de rótulo precisar dela) é lida ANTES e FORA da transação:
        // o Room não fica preso esperando o ContentResolver.
        observeComAgenda(id, label, now, lerAgendaParaReconhecer(db, id, label))
    }

    internal suspend fun observeComAgenda(id: String, label: String, now: Long, agenda: LeituraContatos?) {
        runCommittedTransaction(
            needsPostCommit = { it.ranHeavyPrunes || it.blockedByLabel },
            postCommit = { outcome ->
                // Atualiza o relógio da poda somente depois do commit de observeEmTransacao; rollback tenta de novo na próxima chamada.
                if (outcome.ranHeavyPrunes) markPruned(db, now)
                if (outcome.blockedByLabel) {
                    onLeftWaiting(id)
                    notifyCancelledConfirmations(outcome.clientId, outcome.cancelledConfirmations)
                }
            },
        ) {
            observeEmTransacao(id, label, now, agenda)
        }
    }
    /** Resultado da observação; [ObserveOutcome.blockedByLabel] só é verdadeiro quando o nome novo bloqueou agora ([bloquearAoMudarRotulo]). */
    private suspend fun observeEmTransacao(id: String, label: String, now: Long, agenda: LeituraContatos?): ObserveOutcome {
        require(id.matches(WA_CONVERSATION_ID) && now >= 0)
        val dao = db.dao()
        val current = dao.messagingBinding(id)
        val relogioAtras = current != null && current.lastSeenAt > now && current.lastSeenAt - now <= FUTURE_GENERATION_TOLERANCE_MS
        val vistoEm = if (relogioAtras) current.lastSeenAt else now
        dao.pruneUnknownBindings(now - 7 * 86_400_000L)
        val ranHeavyPrunes = shouldPruneNow(db, now)
        if (ranHeavyPrunes) {
            dao.pruneOldInboundEvents(now - 30L * 86_400_000L)
            dao.pruneOldTerminalOutbox(1_000)
            dao.pruneOldNonHumanSessions(now - 30L * 86_400_000L)
            dao.pruneOldAuditEvents(now - 90L * 86_400_000L, 1_000)
        }
        // Conversa que o app ainda não conhece (ou a que só a fala do dono criou, mesmo após Devolver ao robô): reconhece quem o dono já
        // trouxe ou bloqueou pelo nome. Antes da cota, porque quem nasce ligado ou bloqueado não é um desconhecido e não ocupa vaga.
        val reconhecivel = current == null || ehConversaReconhecivel(db, current)
        if (reconhecivel &&
            reconhecerNaPrimeiraMensagem(db, id, label, vistoEm, current, agenda, jaVerificadaReconhecivel = true)
        ) return ObserveOutcome(ranHeavyPrunes = ranHeavyPrunes)
        if (current == null && dao.unknownBindingCount() >= 100) return ObserveOutcome(ranHeavyPrunes = ranHeavyPrunes)
        val rawIncomingLabel = safeTake(label, 120)
        val cleanIncomingLabel = visibleLabelOrEmpty(rawIncomingLabel)
        val incomingLabel = if (cleanIncomingLabel.isEmpty()) "" else rawIncomingLabel
        val cleanCurrentLabel = current?.displayLabel?.let(::visibleLabelOrEmpty)
        val keepCurrentLabel = current != null &&
            (cleanIncomingLabel.isEmpty() || cleanIncomingLabel == "Conversa") &&
            !cleanCurrentLabel.isNullOrEmpty() &&
            cleanCurrentLabel != "Conversa"
        val preservedLabel = if (keepCurrentLabel) current.displayLabel else incomingLabel
        val labelForBlocking = if (keepCurrentLabel) current.displayLabel else label
        if (current != null && !current.blocked && !reconhecivel) {
            var blockedClientId: String? = null
            var cancelledConfirmations: List<OutboxEntity> = emptyList()
            val blocked = bloquearAoMudarRotulo(db, current, labelForBlocking, vistoEm, agenda) { clientId, confirmations ->
                blockedClientId = clientId
                cancelledConfirmations = confirmations
            }
            if (blocked) {
                return ObserveOutcome(
                    blockedByLabel = true,
                    clientId = blockedClientId,
                    cancelledConfirmations = cancelledConfirmations,
                    ranHeavyPrunes = ranHeavyPrunes,
                )
            }
        }
        // Com pequeno recuo do relógio, só reconhecimento e bloqueio pelo nome agem; fora disso a linha não muda.
        if (relogioAtras) return ObserveOutcome(ranHeavyPrunes = ranHeavyPrunes)
        val updated = current?.copy(displayLabel = preservedLabel, lastSeenAt = now)
            ?: ConversationBinding(
                conversationId = id,
                displayLabel = incomingLabel,
                clientId = null,
                paused = false,
                lastSeenAt = now,
                automationSince = 0,
                lastProcessedAt = 0,
                blocked = false,
                invalidStreak = 0,
                pausedAt = 0,
            )
        dao.saveMessagingBinding(updated)
        return ObserveOutcome(ranHeavyPrunes = ranHeavyPrunes)
    }

    internal companion object {
        internal const val PRUNE_INTERVAL_MS = 60L * 60_000L
        private val lastPruneByDb = WeakHashMap<AppDatabase, Long>()

        private fun shouldPruneNow(db: AppDatabase, now: Long): Boolean {
            val last = synchronized(lastPruneByDb) { lastPruneByDb[db] } ?: return true
            return now < last || now - last >= PRUNE_INTERVAL_MS
        }

        private fun markPruned(db: AppDatabase, now: Long) {
            synchronized(lastPruneByDb) {
                lastPruneByDb[db] = now
            }
        }
    }
    suspend fun get(id: String): ConversationBinding? = db.dao().messagingBinding(id)
    suspend fun clientLinkedElsewhere(id: String, clientId: String): Boolean =
        db.dao().bindingsForClient(clientId).any { it.conversationId != id }
    suspend fun link(id: String, clientId: String): Boolean = db.withTransaction {
        val current = get(id) ?: return@withTransaction false
        if (db.dao().client(clientId) == null || current.clientId != null && current.clientId != clientId) return@withTransaction false
        if (clientLinkedElsewhere(id, clientId)) return@withTransaction false
        db.dao().saveMessagingBinding(current.copy(clientId = clientId, paused = true, invalidStreak = 0, pausedAt = 0L))
        db.dao().cancelPendingOutbox(id)
        true
    }
    /** Atomically switches which registered customer owns this conversation, discarding in-flight session state. */
    suspend fun relink(id: String, clientId: String, now: Long = System.currentTimeMillis()): Boolean {
        val outcome = runCommittedTransaction(
            needsPostCommit = { it is RelinkOutcome.Changed },
            postCommit = { result ->
                if (result is RelinkOutcome.Changed) {
                    onLeftWaiting(id)
                    notifyCancelledConfirmations(result.previousClientId, result.cancelledConfirmations)
                }
            },
        ) {
            relinkInTransaction(id, clientId, now)
        }
        return when (outcome) {
            RelinkOutcome.Rejected -> false
            // Confirmou o cliente que já era: nada mudou, a conversa segue esperando o barbeiro e o aviso fica.
            RelinkOutcome.Unchanged, is RelinkOutcome.Changed -> true
        }
    }
    private sealed interface RelinkOutcome {
        data object Rejected : RelinkOutcome
        data object Unchanged : RelinkOutcome
        data class Changed(
            val previousClientId: String?,
            val cancelledConfirmations: List<OutboxEntity>,
        ) : RelinkOutcome
    }
    private suspend fun relinkInTransaction(id: String, clientId: String, now: Long): RelinkOutcome {
        require(now >= 0)
        val current = get(id) ?: return RelinkOutcome.Rejected
        val dao = db.dao()
        if (dao.client(clientId) == null) return RelinkOutcome.Rejected
        if (clientLinkedElsewhere(id, clientId)) return RelinkOutcome.Rejected
        if (current.clientId == clientId) return RelinkOutcome.Unchanged
        val session = dao.conversation(id)
        val unansweredHumanLimit = isUnansweredHumanLimitPause(current, session)
        val expiredPause = pauseExpired(current, now, session)
        val activePause = current.paused && !expiredPause
        val keepPaused = activePause || (!expiredPause && (session?.paused == true || session?.step == "HUMAN"))
        // A parada da 3ª mensagem não entendida leva a hora dela junto: a sessão HUMAN é apagada aqui, e sem a hora nunca voltaria.
        val keepReturnHour = (activePause && !unansweredHumanLimit) ||
            (!expiredPause && isLoopBreakerHumanWait(current, session))
        // Lê confirmações PENDING e o cliente anterior na mesma transação, antes de cancelar a fila e trocar o vínculo.
        val pendingConfirmations = dao.pendingConfirmations(id)
        val previousClientId = current.clientId ?: session?.clientId
        dao.cancelPendingOutbox(id)
        dao.deleteConversation(id)
        db.menus().delete(id)
        dao.saveMessagingBinding(
            current.copy(
                clientId = clientId,
                paused = keepPaused,
                // Com o contador zerado a tela diria "Você respondeu" sem o dono ter respondido.
                invalidStreak = if (keepReturnHour) current.invalidStreak else 0,
                pausedAt = if (keepReturnHour) current.pausedAt else 0L,
                automationSince = nextGeneration(current.automationSince, now),
                lastProcessedAt = current.lastProcessedAt.coerceAtMost(now),
            ),
        )
        dao.deleteInboundEvent(separadaEventKey(id))
        return RelinkOutcome.Changed(previousClientId, pendingConfirmations)
    }
    private data class PauseOutcome(
        val done: Boolean = false,
        val leftWaiting: Boolean = false,
    )

    /**
     * Pauses automation for a single conversation. When [needsAttention] is true (e.g., per-conversation rate limit),
     * raises invalidStreak to LOOP_BREAKER_LIMIT so the existing UI surfaces it under "Precisa de você".
     */
    suspend fun pause(id: String, needsAttention: Boolean = false, now: Long = System.currentTimeMillis()): Boolean {
        val outcome = runCommittedTransaction(
            needsPostCommit = { it.leftWaiting },
            postCommit = { onLeftWaiting(id) },
        ) {
            pauseInTransaction(id, needsAttention, now)
        }
        return outcome.done
    }

    /**
     * Pausa a conversa somente se ela ainda pertence à mesma geração/vínculo observado antes do estouro de cota
     * e não foi bloqueada concorrentemente (evita sobrescrever block/resume/relink/separate/unlink).
     */
    internal suspend fun pauseIfCurrent(
        expected: ConversationBinding,
        needsAttention: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val outcome = runCommittedTransaction(
            needsPostCommit = { it.leftWaiting },
            postCommit = { onLeftWaiting(expected.conversationId) },
        ) {
            pauseInTransaction(
                id = expected.conversationId,
                needsAttention = needsAttention,
                now = now,
                expected = expected,
            )
        }
        return outcome.done
    }
    private suspend fun pauseInTransaction(
        id: String,
        needsAttention: Boolean,
        now: Long,
        expected: ConversationBinding? = null,
    ): PauseOutcome {
        require(now >= 0)
        val current = get(id) ?: return PauseOutcome()
        if (expected != null && (
                current.blocked ||
                    current.automationSince != expected.automationSince ||
                    current.clientId != expected.clientId
                )
        ) {
            return PauseOutcome()
        }
        var leftWaiting = false
        val session = db.dao().conversation(id)
        if (isLoopBreakerHumanWait(current, session)) {
            if (needsAttention) {
                // Limite de mensagens durante a parada da 3ª não entendida: já está calada e já tem a hora da volta.
                db.dao().cancelPendingOutbox(id)
                return PauseOutcome(done = true)
            }
            // O dono respondeu: vira pausa comum dele. A sessão HUMAN sai, senão as telas diriam que o cliente pediu o barbeiro.
            db.dao().deleteConversation(id)
            db.menus().delete(id)
            leftWaiting = true
        }
        val nextStreak = if (needsAttention) {
            maxOf(current.invalidStreak, OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        } else {
            0
        }
        // Limite (needsAttention) com pedido de barbeiro ainda sem resposta (vínculo não pausado + HUMAN, ou já em pausa por limite + HUMAN) nunca volta sozinho.
        val waitingUnanswered = needsAttention &&
            session?.step == "HUMAN" &&
            (!current.paused || isUnansweredHumanLimitPause(current, session))
        val pausedAt = when {
            waitingUnanswered -> 0L
            needsAttention && current.paused && current.pausedAt - now <= FUTURE_GENERATION_TOLERANCE_MS -> current.pausedAt
            else -> now
        }
        db.dao().saveMessagingBinding(current.copy(paused = true, invalidStreak = nextStreak, pausedAt = pausedAt))
        db.dao().cancelPendingOutbox(id)
        return PauseOutcome(done = true, leftWaiting = leftWaiting)
    }
    private data class ResumeOutcome(
        val resumed: Boolean = false,
        val clientId: String? = null,
        val cancelledConfirmations: List<OutboxEntity> = emptyList(),
    )

    suspend fun resume(id: String, now: Long = System.currentTimeMillis()): Boolean {
        val outcome = runCommittedTransaction(
            needsPostCommit = { it.resumed },
            postCommit = { result ->
                onLeftWaiting(id)
                notifyCancelledConfirmations(result.clientId, result.cancelledConfirmations)
            },
        ) {
            resumeInTransaction(id, now)
        }
        return outcome.resumed
    }

    /**
     * "Devolver ao robô": o ÚNICO caminho do botão da tela Conversas, do cartão da tela Clientes e do botão da notificação.
     *
     * Com [requireWaitingForBarber] (cartão e notificação) só age se a conversa ainda está em pedido de atendente
     * (sessão em HUMAN) e não está bloqueada. A pausa do dono NÃO impede: depois que o barbeiro responde no WhatsApp a
     * conversa fica pausada E em HUMAN, e é exatamente aí que ele devolve. Sem sessão HUMAN, pausada ou não, não mexe.
     * Nunca toca a pausa geral do robô nem desbloqueia. Sem [requireWaitingForBarber] (tela Conversas) devolve também a
     * conversa que o dono pausou, como sempre fez.
     */
    suspend fun returnToRobot(
        id: String,
        requireWaitingForBarber: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): ReturnToRobotResult = DataMaintenanceLock.withProcessingIfIdle {
        val (result, _) = runCommittedTransaction(
            needsPostCommit = { it.first == ReturnToRobotResult.RETURNED },
            postCommit = { (_, cancelled) ->
                onLeftWaiting(id)
                notifyCancelledConfirmations(cancelled.clientId, cancelled.confirmations)
            },
        ) {
            val current = get(id)
            if (requireWaitingForBarber) {
                val waiting = current != null && !current.blocked && db.dao().conversation(id)?.step == "HUMAN"
                if (!waiting) return@runCommittedTransaction ReturnToRobotResult.NOT_WAITING to CancelledConfirmations()
            }
            val clientId = current?.clientId
            when {
                clientId != null && clientLinkedElsewhere(id, clientId) ->
                    ReturnToRobotResult.CLIENT_LINKED_ELSEWHERE to CancelledConfirmations()
                else -> {
                    val outcome = resumeInTransaction(id, now)
                    if (outcome.resumed) {
                        ReturnToRobotResult.RETURNED to CancelledConfirmations(outcome.clientId, outcome.cancelledConfirmations)
                    } else {
                        ReturnToRobotResult.FAILED to CancelledConfirmations()
                    }
                }
            }
        }
        result
    } ?: ReturnToRobotResult.MAINTENANCE

    /**
     * Retoma a conversa dentro da transação do chamador se a pausa já passou de 1 hora (ver [pauseExpired]).
     * Usa como geração 1 ms antes do segundo em que `pausedAt + PAUSE_AUTO_RESUME_MS` cai (o WhatsApp trunca horários
     * no segundo), para processar mensagens posteriores à expiração neste mesmo lote e ignorar as de dentro da hora pausada.
     */
    internal suspend fun autoResumeIfExpired(id: String, now: Long): Boolean = db.withTransaction {
        require(now >= 0)
        val current = get(id) ?: return@withTransaction false
        val session = db.dao().conversation(id)
        if (!pauseExpired(current, now, session)) return@withTransaction false
        // O WhatsApp pode entregar o horário da mensagem truncado no segundo: a geração começa 1 ms antes do segundo em que a
        // hora venceu, para não perder a mensagem do cliente mandada logo depois da virada (ex.: pausa às 10:00:00.500,
        // mensagem às 11:00:00.800 com horário 11:00:00.000).
        val expiry = if (current.pausedAt > Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS) {
            Long.MAX_VALUE
        } else {
            current.pausedAt + PAUSE_AUTO_RESUME_MS
        }
        val generation = ((expiry / 1000L) * 1000L - 1L).coerceAtLeast(0L)
        // Desfazer um bloqueio devolve a hora ORIGINAL da pausa com uma geração nova: a volta não recua para antes dela.
        val floor = if (current.automationSince - now > FUTURE_GENERATION_TOLERANCE_MS) 0L else current.automationSince
        resumeRowInTransaction(current, maxOf(generation, floor)).resumed
    }

    /**
     * Puxa de volta `automationSince`, `lastProcessedAt` e `pausedAt` gravados no futuro além de
     * [FUTURE_GENERATION_TOLERANCE_MS] (relógio adiantado e depois corrigido). Em conversa pausada, `pausedAt` vira
     * `now` uma vez para a pausa durar no máximo 1 h a partir da primeira mensagem com o relógio certo. Só mexe nas
     * marcas além da tolerância; devolve `null` se nada mudou.
     */
    internal suspend fun pullBackFutureMarksIfNeeded(binding: ConversationBinding, now: Long): ConversationBinding? {
        if (binding.blocked || now < 0L) return null
        val futureAutomation = binding.automationSince - now > FUTURE_GENERATION_TOLERANCE_MS
        val futureProcessed = binding.lastProcessedAt - now > FUTURE_GENERATION_TOLERANCE_MS
        val candidateFuturePausedAt = (binding.paused || binding.invalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT) &&
            binding.pausedAt > 0L &&
            binding.pausedAt - now > FUTURE_GENERATION_TOLERANCE_MS
        if (!futureAutomation && !futureProcessed && !candidateFuturePausedAt) return null
        return db.withTransaction {
            val session = if (candidateFuturePausedAt) db.dao().conversation(binding.conversationId) else null
            val futurePausedAt = candidateFuturePausedAt && (
                (binding.paused && !isUnansweredHumanLimitPause(binding, session)) ||
                    isLoopBreakerHumanWait(binding, session)
                )
            if (!futureAutomation && !futureProcessed && !futurePausedAt) return@withTransaction null
            val pulled = pulledBackClockMark(now)
            val preserveRecognition = futureAutomation && ehConversaReconhecivel(db, binding)
            val updated = binding.copy(
                automationSince = if (futureAutomation) pulled else binding.automationSince,
                lastProcessedAt = if (futureProcessed) pulled else binding.lastProcessedAt,
                pausedAt = if (futurePausedAt) now.coerceAtLeast(1L) else binding.pausedAt,
            )
            db.dao().saveMessagingBinding(updated)
            if (preserveRecognition && updated.automationSince > 0L) {
                db.dao().insertEvent(InboundEventEntity(devolvidaEventKey(binding.conversationId, updated.automationSince), now))
            }
            updated
        }
    }

    private suspend fun resumeInTransaction(id: String, now: Long): ResumeOutcome {
        require(now >= 0)
        val current = get(id) ?: return ResumeOutcome()
        return resumeRowInTransaction(current, now)
    }

    private suspend fun resumeRowInTransaction(current: ConversationBinding, generationNow: Long): ResumeOutcome {
        if (current.blocked) return ResumeOutcome()
        val id = current.conversationId
        val dao = db.dao()
        if (current.clientId != null && dao.client(current.clientId) == null) return ResumeOutcome()
        // Never hand a shared customer record back to the robot: the other conversation would see this one's bookings.
        if (current.clientId != null && clientLinkedElsewhere(id, current.clientId)) return ResumeOutcome()
        val preserveRecognition = ehConversaReconhecivel(db, current)
        val nextGen = nextGeneration(current.automationSince, generationNow)
        val pendingConfirmations = dao.pendingConfirmations(id)
        val clientId = current.clientId ?: dao.conversation(id)?.clientId
        dao.cancelPendingOutbox(id)
        // A deliberate operator restart cannot resurrect a previous customer's selections.
        dao.deleteConversation(id)
        db.menus().delete(id)
        dao.saveMessagingBinding(
            current.copy(
                paused = false,
                invalidStreak = 0,
                pausedAt = 0L,
                automationSince = nextGen,
                lastProcessedAt = current.lastProcessedAt.coerceAtMost(generationNow),
            ),
        )
        if (preserveRecognition && nextGen > 0L) {
            dao.insertEvent(InboundEventEntity(devolvidaEventKey(id, nextGen), generationNow))
        }
        return ResumeOutcome(resumed = true, clientId = clientId, cancelledConfirmations = pendingConfirmations)
    }
    /** Blocks this conversation without deleting the customer record or existing appointments. */
    suspend fun block(id: String): Boolean {
        val cancelled = runCommittedTransaction(
            needsPostCommit = { it != null },
            postCommit = { result ->
                if (result != null) {
                    onLeftWaiting(id)
                    notifyCancelledConfirmations(result.clientId, result.confirmations)
                }
            },
        ) {
            blockInTransaction(id)
        }
        return cancelled != null
    }
    private suspend fun blockInTransaction(id: String): CancelledConfirmations? {
        val current = get(id) ?: return null
        val dao = db.dao()
        val pendingConfirmations = dao.pendingConfirmations(id)
        val clientId = current.clientId ?: dao.conversation(id)?.clientId
        dao.saveMessagingBinding(current.copy(blocked = true, paused = true, invalidStreak = 0, pausedAt = 0L))
        dao.cancelPendingOutbox(id)
        dao.deleteConversation(id)
        db.menus().delete(id)
        dao.deleteInboundEvent(soltaEventKey(id))
        return CancelledConfirmations(clientId, pendingConfirmations)
    }
    /** Unblocks this conversation so the next incoming message is handled again. */
    suspend fun unblock(id: String, now: Long = System.currentTimeMillis()): Boolean =
        unblockWithPostCommit(id, now, marcarSolta = true)

    /** Desbloqueio do Desfazer da importação: não é escolha à mão, então não grava a marca `solta:`. */
    internal suspend fun unblockSemMarcaSolta(id: String, now: Long = System.currentTimeMillis()): Boolean =
        unblockWithPostCommit(id, now, marcarSolta = false)

    private suspend fun unblockWithPostCommit(id: String, now: Long, marcarSolta: Boolean): Boolean =
        runCommittedTransaction(
            needsPostCommit = { it },
            postCommit = { onLeftWaiting(id) },
        ) {
            unblockInTransaction(id, now, marcarSolta)
        }

    private suspend fun unblockInTransaction(id: String, now: Long, marcarSolta: Boolean): Boolean {
        require(now >= 0)
        val current = get(id) ?: return false
        db.dao().cancelPendingOutbox(id)
        db.dao().deleteConversation(id)
        db.menus().delete(id)
        db.dao().saveMessagingBinding(
            current.copy(
                blocked = false,
                paused = false,
                invalidStreak = 0,
                pausedAt = 0L,
                automationSince = nextGeneration(current.automationSince, now),
                lastProcessedAt = current.lastProcessedAt.coerceAtMost(now),
            ),
        )
        if (marcarSolta && current.blocked && !isContactPreBlock(current)) {
            gravarEscolhaDoDono(db.dao(), soltaEventKey(id), now)
        }
        return true
    }
    /** Serializes the final effect with operator rebind/pause/block transactions. Claim is committed separately. */
    suspend fun deliverIfCurrent(expected: ConversationBinding, permitted: () -> Boolean, effect: () -> SendResult): SendResult = db.withTransaction {
        val outboxSend = currentCoroutineContext()[OutboxSend]
        val outboxRow = outboxSend?.let { db.dao().outboxMessage(it.outboxId) }
        val outboxStillClaimed = outboxSend == null || (
            outboxRow != null &&
                outboxRow.conversationId == expected.conversationId &&
                outboxRow.state == "UNCERTAIN" &&
                outboxSend.partnerIds.all { partnerId ->
                    db.dao().outboxMessage(partnerId)?.let {
                        it.conversationId == expected.conversationId && it.state == "UNCERTAIN"
                    } == true
                }
            )
        val current = get(expected.conversationId)
        val session = db.dao().conversation(expected.conversationId)
        // HUMAN cala o robô, menos o aviso/lembrete do pedido de barbeiro que está sendo enviado AGORA: a linha que o despachante
        // reivindicou ([OutboxSend], levada pelo contexto da corrotina até aqui) tem de ser `handoff:`/`wait:` da própria conversa e estar reivindicada (UNCERTAIN). Uma linha velha esquecida em
        // UNCERTAIN por uma queda, ou qualquer outra resposta, não abre esta camada.
        val handoffInFlight = session?.step == "HUMAN" && outboxSend != null && outboxStillClaimed &&
            outboxRow != null && HumanWaiting.isNotice(outboxRow.deduplicationKey)
        if (!outboxStillClaimed || current == null || current.blocked || current.paused || current.clientId == null || current.clientId != expected.clientId ||
            current.automationSince != expected.automationSince || session?.paused == true || (session?.step == "HUMAN" && !handoffInFlight) ||
            clientLinkedElsewhere(expected.conversationId, current.clientId) || !permitted()) {
            SendResult.Unavailable("Vínculo ou autorização alterados")
        } else effect()
    }
    suspend fun unlink(id: String): Boolean = runCommittedTransaction(
        needsPostCommit = { it },
        postCommit = { onLeftWaiting(id) },
    ) {
        unlinkInTransaction(id)
    }
    private suspend fun unlinkInTransaction(id: String): Boolean {
        val current = get(id) ?: return false
        db.dao().saveMessagingBinding(current.copy(clientId = null, paused = true, invalidStreak = 0, pausedAt = 0L))
        db.dao().cancelPendingOutbox(id)
        db.dao().deleteConversation(id)
        db.menus().delete(id)
        return true
    }
    /** Unlinks this conversation and leaves it active so the next message creates a fresh customer record. */
    suspend fun separate(id: String, now: Long = System.currentTimeMillis()): Boolean {
        val cancelled = runCommittedTransaction(
            needsPostCommit = { it != null },
            postCommit = { result ->
                if (result != null) {
                    onLeftWaiting(id)
                    notifyCancelledConfirmations(result.clientId, result.confirmations)
                }
            },
        ) {
            separateInTransaction(id, now)
        }
        return cancelled != null
    }
    private suspend fun separateInTransaction(id: String, now: Long): CancelledConfirmations? {
        require(now >= 0)
        val current = get(id) ?: return null
        if (current.blocked) return null
        val dao = db.dao()
        val pendingConfirmations = dao.pendingConfirmations(id)
        val clientId = current.clientId ?: dao.conversation(id)?.clientId
        dao.cancelPendingOutbox(id)
        dao.deleteConversation(id)
        db.menus().delete(id)
        dao.saveMessagingBinding(
            current.copy(
                clientId = null,
                paused = false,
                invalidStreak = 0,
                pausedAt = 0L,
                automationSince = nextGeneration(current.automationSince, now),
                lastProcessedAt = current.lastProcessedAt.coerceAtMost(now),
            ),
        )
        dao.insertEvent(InboundEventEntity(separadaEventKey(id), now))
        return CancelledConfirmations(clientId, pendingConfirmations)
    }
}

private fun isBeyondFutureTolerance(mark: Long, now: Long): Boolean =
    now <= Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS &&
        mark > now + FUTURE_GENERATION_TOLERANCE_MS

/**
 * Next automation generation: always different from the current one (so stale work is rejected),
 * and never in the future. A generation recorded while the clock was ahead would otherwise make the
 * conversation ignore every new message until the real clock caught up.
 */
internal fun nextGeneration(current: Long, now: Long): Long =
    if (isBeyondFutureTolerance(current, now)) {
        now.coerceAtLeast(0L)
    } else {
        maxOf(now, if (current == Long.MAX_VALUE) Long.MAX_VALUE else current + 1L)
    }

// Small backward clock steps keep the generation increasing; only a generation far in the future is pulled back.
internal const val FUTURE_GENERATION_TOLERANCE_MS = 10 * 60_000L

// Marca puxada quando o relógio volta: fica 1 ms abaixo da janela de 5 min para responder mensagens novas sem reabrir antigas.
internal fun pulledBackClockMark(now: Long): Long = when {
    now <= 1L -> 0L
    now <= OperationalEventAge.ARRIVAL_LIMIT_MS + 1L -> 1L
    else -> now - OperationalEventAge.ARRIVAL_LIMIT_MS - 1L
}

internal fun effectiveClockMark(mark: Long, now: Long): Long =
    if (isBeyondFutureTolerance(mark, now)) pulledBackClockMark(now) else mark

// Para fala do dono quando a marca veio do futuro: mantém a janela de 60 min sem afrouxar o corte de 5 min do cliente.
internal fun effectiveOwnClockMark(mark: Long, now: Long): Long =
    if (isBeyondFutureTolerance(mark, now)) {
        if (now <= OperationalEventAge.OWN_OBSERVABLE_MS + 1L) 0L else now - OperationalEventAge.OWN_OBSERVABLE_MS - 1L
    } else {
        mark
    }

private fun visibleLabelOrEmpty(raw: String): String =
    contactDisplayName(raw).takeIf(::isReadableDisplayName).orEmpty()
