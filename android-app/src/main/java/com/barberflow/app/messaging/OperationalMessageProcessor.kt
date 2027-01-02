package com.barberflow.app.messaging

import android.os.Build
import android.util.Log
import com.barberflow.app.data.DataMaintenanceLock
import androidx.room.withTransaction
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.contactDisplayName
import com.barberflow.app.contatos.isReadableDisplayName
import com.barberflow.app.contatos.lerFonteContatos
import com.barberflow.app.contatos.precisaLerAgendaParaReconhecer
import com.barberflow.app.conversas.safeConversationName
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.REFUSAL_SIGNS
import com.barberflow.app.conversation.isClearYes
import com.barberflow.app.conversation.menuOptionNumber
import com.barberflow.app.conversation.splitGreeting
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.coroutineContext

class OperationalMessageProcessor(
    private val db: AppDatabase,
    private val adapter: MessagingAdapter,
    private val enabled: suspend () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    // Pass by name only: a trailing lambda would bind here instead of `now`.
    private val onDispatch: (ConversationBinding) -> Unit = {},
    private val settings: MessagingSettings? = null,
    // Pass by name only; defaults to ReplyPacing.None so existing tests never sleep. Production injects ReplyPacing.Default.
    private val replyPacing: ReplyPacing = ReplyPacing.None,
    // Pass by name only: separates "notification snapshot still matches" from robot authorization (`enabled`).
    private val snapshotCurrent: suspend () -> Boolean = { true },
    // Pass by name only: distinguishes a dismissed notification (currentNotification() == null) from an updated one.
    private val notificationDismissed: suspend () -> Boolean = { false },
    // Pass by name only: true when a fresh notification superseded a sleeping retry timer in WhatsAppNotificationService.
    private val resetBackoffOnEmpty: Boolean = false,
    // Pass by name only: Android API level (defaults to Build.VERSION.SDK_INT).
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    // Pass by name only: avisos ao dono (cliente pediu o barbeiro, horário marcado/cancelado/remarcado). Chamado DEPOIS que a
    // transação do lote gravou, nunca dentro dela, e uma falha aqui nunca derruba o robô.
    private val onOwnerNotice: suspend (OwnerNotice) -> Unit = {},
    // Pass by name only: devolve `(blindFrom, blindUntil)` ativos em `now` (limpando janela expirada). `(0L, 0L)` = sem janela.
    private val blindWindow: (Long) -> Pair<Long, Long> = { 0L to 0L },
    // Pass by name only: primeira reconexão da janela ativa em `now` (janela juntada); 0 = sem registro, vale `blindUntil`.
    private val blindResumeAt: (Long) -> Long = { 0L },
    // Pass by name only: coleta clientes nascidos no escuro que passaram de 60 min (aviso único por janela à dona).
    // `windowFrom` identifica a janela pelo INÍCIO: uma 2ª queda que junta as janelas avança o fim, não o início.
    private val onBlindOverdue: suspend (conversationId: String, displayName: String, windowFrom: Long) -> Unit = { _, _, _ -> },
    // Pass by name only: leitura pura (zero E/S, zero SharedPreferences.commit()) para uso dentro de db.withTransaction.
    // Quando omitido, delega a [enabled].
    private val enabledInTransaction: (() -> Boolean)? = null,
) {
    /** Linha de outbox preservada de um balão anterior (ex.: lista reconstruída ou pergunta do nome) tentada neste lote. */
    @Volatile
    internal var lastCarriedOutboxId: String? = null
        private set

    /** Instante seguro para reprocessar um lote recusado só por pequeno adiantamento do relógio (<= MAX_RETRY_DELAY_MS). */
    @Volatile
    internal var futureSkewRetryAt: Long? = null
        private set

    /** Instante pendente de uma linha de outbox adiada apenas porque nextAttemptAt > now() (recuo de relógio). */
    @Volatile
    internal var pendingBackoffRetryAt: Long? = null
        private set

    // Shares the lock with restore/erase: a batch never writes while local data is being replaced.
    // Lock order: processorMutex -> DataMaintenanceLock.processingMutex -> Room withTransaction -> Alerts.LOCK.
    suspend fun process(
        batch: OperationalBatch,
        receivedAt: Map<String, Long> = emptyMap(),
        carriedOwnEvents: List<OperationalEvent> = emptyList(),
        carriedOwnPrecedence: Map<String, Set<String>> = emptyMap(),
    ): SendResult? {
        if (DataMaintenanceLock.isMaintenanceActive) return null
        check(!DataMaintenanceLock.isHoldingProcessingLock(coroutineContext)) {
            "OperationalMessageProcessor.process não pode rodar dentro de withProcessingIfIdle"
        }
        return processorMutex.withLock<SendResult?> outerLock@{
            val phaseA = DataMaintenanceLock.withProcessingIfIdle<PhaseAResult> phaseALock@{
                val capturedEpoch = DataMaintenanceLock.currentMaintenanceEpoch
                lastCarriedOutboxId = null
                futureSkewRetryAt = null
                pendingBackoffRetryAt = null
                val currentTime = now()
                if (!batch.identityHash.matches(IDENTITY_HASH_REGEX)) {
                    return@phaseALock PhaseAResult.Step(DispatchStep.Finished(null))
                }
                if (currentTime < 0) {
                    if (batch.events.any { !it.own && !it.media }) {
                        recordSilence("Horário do aparelho inválido; o robô não respondeu")
                    }
                    return@phaseALock PhaseAResult.Step(DispatchStep.Finished(null))
                }
                if (batch.events.isEmpty() || batch.events.size > 25 || batch.events.any {
                        it.eventKey.isBlank() || it.body.isBlank() || it.body.length > 4096
                    }
                ) return@phaseALock PhaseAResult.Step(DispatchStep.Finished(null))
        // A fala do dono carregada de uma versão antiga da notificação vale o mesmo: relógio recuado = não se sabe se ela
        // veio antes ou depois da mensagem; na dúvida o robô não responde (o lote inteiro é recusado, como no caso abaixo).
        val hasInvalidTimestamp = batch.events.any { it.timestamp <= 0 }
        var maxFutureTimestamp = Long.MIN_VALUE
        for (event in batch.events) {
            if (event.timestamp > currentTime && event.timestamp > maxFutureTimestamp) {
                maxFutureTimestamp = event.timestamp
            }
        }
        for (event in carriedOwnEvents) {
            if (event.own && event.timestamp > currentTime && event.timestamp > maxFutureTimestamp) {
                maxFutureTimestamp = event.timestamp
            }
        }
        val hasFutureTimestamp = maxFutureTimestamp > currentTime
        if (hasInvalidTimestamp || hasFutureTimestamp) {
            val retryableFutureSkew = !hasInvalidTimestamp &&
                hasFutureTimestamp &&
                (maxFutureTimestamp - currentTime) <= OperationalEventDispatcher.MAX_RETRY_DELAY_MS
            if (retryableFutureSkew) {
                futureSkewRetryAt = if (maxFutureTimestamp > Long.MAX_VALUE - FUTURE_SKEW_BUFFER_MS) {
                    Long.MAX_VALUE
                } else {
                    maxFutureTimestamp + FUTURE_SKEW_BUFFER_MS
                }
            } else if (settings != null && hasUnseenClientTextEvent(db, batch.events)) {
                val reason = if (hasFutureTimestamp) {
                    FUTURE_TIMESTAMP_SILENCE_REASON
                } else {
                    "Mensagem com horário inválido; o robô não respondeu"
                }
                recordSilence(reason)
            }
            return@phaseALock PhaseAResult.Step(DispatchStep.Finished(null))
        }
        // Prazo contado da chegada ao robô: quem chegou fresco ainda vale depois de esperar na fila (até 30 min).
        // Se o processo morreu e perdeu a memória de chegada, o evento já gravado em inbound_events traz o receivedAt original.
        // Exceção de janela de cegueira: mensagem de texto nunca vista (sem linha em inbound_events) que nasceu entre
        // blindFrom e blindUntil e foi vista a partir de blindUntil vale até 60 min; acima disso entra na lista à dona.
        val (blindFrom, blindUntil) = blindWindow(currentTime)
        val blindResumedAt = blindResumeAt(currentTime)
        val blindActive = OperationalEventAge.blindWindowActive(blindFrom, blindUntil, currentTime)
        val effectiveReceivedAt = resolveOperationalReceivedAt(db, batch.events + carriedOwnEvents, receivedAt)
        val blindOverdueEvents = mutableListOf<OperationalEvent>()
        val blindClientTextEvents = if (blindActive) {
            batch.events.filter { !it.own && !it.media }
        } else {
            emptyList()
        }
        // Nova tentativa de um lote da janela de cegueira: basta UMA mensagem do lote ainda ter a resposta PENDING para o lote
        // todo ser tratado como a tentativa que concluiu o envio. As outras já estão em inbound_events e entram como repetidas
        // ("1" duas vezes não gera 2ª linha), mas precisam estar no lote: sem elas a última mensagem deixa de ser a que o
        // vínculo já processou e a confirmação do horário gravado fica PENDING para sempre.
        val blindRetryInProgress = if (blindClientTextEvents.isEmpty()) {
            false
        } else {
            loadOutboxByIds(db, blindClientTextEvents.map { "reply:${it.eventKey}" })
                .values
                .any { it.conversationId == batch.identityHash && it.state == "PENDING" && it.attempts < 3 }
        }
        // Carrega em lote os receivedAt gravados em inbound_events apenas para mensagens não-regulares sob janela de cegueira:
        // não confundir com effectiveReceivedAt (que também contém horários só em RAM — seenInDb exige storedAt != null).
        val blindStoredAtByKey = if (blindClientTextEvents.isEmpty()) {
            emptyMap()
        } else {
            val nonRegularKeys = blindClientTextEvents
                .filter { !OperationalEventAge.answerable(it.timestamp, effectiveReceivedAt[it.eventKey], currentTime) }
                .map { it.eventKey }
            loadInboundReceivedAtByKeys(db, nonRegularKeys)
        }
        val answerableEvents = batch.events
            .filter { event ->
                if (event.own) {
                    OperationalEventAge.observableOwn(event.timestamp, currentTime)
                } else if (event.media || !blindActive) {
                    OperationalEventAge.answerable(event.timestamp, effectiveReceivedAt[event.eventKey], currentTime)
                } else {
                    val regular = OperationalEventAge.answerable(event.timestamp, effectiveReceivedAt[event.eventKey], currentTime)
                    if (regular) {
                        true
                    } else {
                        val storedAt = blindStoredAtByKey[event.eventKey]
                        val bornInDark = OperationalEventAge.bornInBlindWindow(
                            timestamp = event.timestamp,
                            receivedAt = effectiveReceivedAt[event.eventKey],
                            now = currentTime,
                            blindFrom = blindFrom,
                            blindUntil = blindUntil,
                            seenInDb = storedAt != null,
                            resumedAt = blindResumedAt,
                        )
                        if (bornInDark) {
                            if (currentTime - event.timestamp <= OperationalEventAge.BLIND_ANSWER_LIMIT_MS) {
                                true
                            } else {
                                blindOverdueEvents += event
                                false
                            }
                        } else if (
                            storedAt != null &&
                            // >= blindFrom (não blindUntil): numa 2ª queda as janelas se juntam e blindUntil avança;
                            // a resposta PENDING da 1ª varredura ainda precisa concluir (só reenvia a mesma linha).
                            storedAt >= blindFrom &&
                            event.timestamp in blindFrom..blindUntil &&
                            currentTime - event.timestamp <= OperationalEventAge.BLIND_ANSWER_LIMIT_MS &&
                            blindRetryInProgress
                        ) {
                            // Retry de uma resposta nascida no escuro que ficou PENDING na tentativa anterior:
                            // como eventKey já está em inbound_events, nunca gera 2ª resposta, apenas conclui o envio.
                            true
                        } else {
                            false
                        }
                    }
                }
            }
        // Fala da dona nascida no escuro: com a janela ativa, a hora que conta é a da mensagem do cliente que o robô vai
        // responder, não a da reconexão. Uma fala de mais de 60 min "de agora" que ainda cobre essa mensagem (a pausa de 1 hora
        // começou menos de 1 hora antes dela) precisa chegar ao robô, senão ele responde por cima da dona. Sem limite inferior
        // em blindFrom: a dona que falou 10 min ANTES da queda cobre a mensagem do cliente de 20 min depois dela, e a pausa de
        // 1 hora dessa fala ainda a alcança (mesma conta de maybeCollectBlindOverdue). Fala já vista antes não pausa de novo.
        val blindOwnKeys: Set<String> = run {
            if (!blindActive) return@run emptySet()
            val oldestAnswered = answerableEvents.filter { !it.own && !it.media }.minOfOrNull { it.timestamp }
                ?: return@run emptySet()
            val answeredKeys = answerableEvents.mapTo(HashSet()) { it.eventKey }
            batch.events.asSequence()
                .filter {
                    it.own && it.eventKey !in answeredKeys &&
                        it.timestamp <= blindUntil &&
                        it.timestamp <= currentTime &&
                        it.timestamp > oldestAnswered - PAUSE_AUTO_RESUME_MS
                }
                .mapTo(HashSet()) { it.eventKey }
        }
        val events = (
            if (blindOwnKeys.isEmpty()) {
                answerableEvents
            } else {
                val answeredKeys = answerableEvents.mapTo(HashSet()) { it.eventKey }
                batch.events.filter { it.eventKey in answeredKeys || it.eventKey in blindOwnKeys }
            }
            ).sortedBy { it.timestamp }
        val answerableKeys = events.mapTo(HashSet()) { it.eventKey }
        val expiredOutboxIds = batch.events.asSequence()
            .filter { !it.own && !it.media && it.eventKey !in answerableKeys }
            .map { "reply:${it.eventKey}" }
            .toSet()
        // Chegou atrasada (celular do salão sem internet) e fica sem resposta: o "ok" que vier junto não vale para o que saiu antes dela.
        forgetSentBeforeUnanswered(batch.identityHash, batch.events.filter { it.eventKey !in answerableKeys })
        // Falas próprias de uma versão antiga da notificação que a fila substituiu: não estão em batch.events (que tem de
        // bater com a notificação ao vivo), mas o robô precisa vê-las para pausar por "Você" e checar o eco como sempre.
        val batchKeys = batch.events.mapTo(HashSet()) { it.eventKey }
        // Mesma regra do lote (blindOwnKeys) para a fala carregada de uma versão anterior da notificação: com a janela ativa,
        // vale a fala feita no escuro que ainda cobre a mensagem do cliente que o robô vai responder.
        val oldestAnsweredClient = if (blindActive) {
            answerableEvents.filter { !it.own && !it.media }.minOfOrNull { it.timestamp }
        } else {
            null
        }
        val carriedOwn = carriedOwnEvents.asSequence()
            .filter {
                it.own && it.eventKey !in batchKeys && it.eventKey.isNotBlank() && it.body.isNotBlank() &&
                    it.body.length <= 4096 && it.timestamp > 0 && it.timestamp <= currentTime &&
                    (
                        OperationalEventAge.observableOwn(it.timestamp, currentTime) ||
                            (
                                oldestAnsweredClient != null &&
                                    it.timestamp <= blindUntil &&
                                    it.timestamp > oldestAnsweredClient - PAUSE_AUTO_RESUME_MS
                                )
                        )
            }
            .distinctBy { it.eventKey }
            .sortedBy { it.timestamp }
            .toList()
            // Teto de 25: ficam as MAIS RECENTES. A fala que importa é a última da dona; com mais de 25 ecos do robô, pegar
            // as mais antigas a deixava de fora e o robô respondia por cima dela.
            .takeLast(25)
        val eventsAndCarried = events + carriedOwn
        // Só a fala do dono (carregada) já basta para seguir: ela precisa pausar a conversa mesmo sem mensagem respondível.
        if (eventsAndCarried.isEmpty()) {
            val expiredOutcome = if (expiredOutboxIds.isNotEmpty() && snapshotCurrent()) {
                cancelExpiredPendingConfirmations(batch.identityHash, expiredOutboxIds)
            } else {
                null
            }
            val collectedBlindOverdue = maybeCollectBlindOverdue(
                batch = batch,
                blindOverdueEvents = blindOverdueEvents,
                carriedOwnEvents = carriedOwnEvents,
                currentTime = currentTime,
                blindFrom = blindFrom,
                blindUntil = blindUntil,
            )
            if (expiredOutcome == null && !collectedBlindOverdue && settings != null && hasUnseenClientTextEvent(db, batch.events)) {
                recordSilence("Mensagem com mais de 5 minutos; o robô não responde mensagens antigas")
            }
            return@phaseALock PhaseAResult.Step(DispatchStep.Finished(null))
        }
        if (!snapshotCurrent()) {
            // Notificação dispensada ou trocada: o lote não responde, mas a fala do dono nele é fato e precisa pausar a conversa.
            pauseForOwnerSpeechOfStaleBatch(batch.identityHash, batch.displayLabel, eventsAndCarried.filter { it.own }, currentTime)
            forgetSentBeforeUnanswered(batch.identityHash, events)
            return@phaseALock PhaseAResult.Step(DispatchStep.Finished(null))
        }
        if (!isAndroidSupportedForRobot(sdkInt)) {
            if (settings != null && hasUnseenClientTextEvent(db, events)) {
                recordSilence(UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
            }
            return@phaseALock PhaseAResult.Step(DispatchStep.Finished(null))
        }
        // O `observe` pode bloquear a conversa pelo nome novo (o dono bloqueou o contato): o aviso "pediu o barbeiro" dela sai,
        // e confirmações de horário já gravado que estavam PENDING (canceladas na mesma transação) avisam o dono uma vez.
        val observedLeftWaiting = mutableListOf<String>()
        var labelBlockedClientId: String? = null
        var labelBlockedConfirmations: List<OutboxEntity> = emptyList()
        val bindings = ConversationBindings(
            db,
            onLeftWaiting = { observedLeftWaiting += it },
            onLabelBlockedConfirmations = { clientId, confirmations ->
                labelBlockedClientId = clientId
                labelBlockedConfirmations = confirmations
            },
        )
        settings?.releaseExpiredHourlyLimitPauseIfNeeded()
        val wasEnabled = enabled()
        // Ouvinte caiu entre a checagem do serviço e aqui: a bandeja não está legível, então "robô desligado" seria falso e
        // queimaria a mensagem do cliente em inbound_events. A mensagem do cliente não é gravada (a releitura da bandeja na
        // reconexão a traz de volta), mas a fala do dono no lote é fato e precisa pausar a conversa.
        if (!wasEnabled && listenerDroppedWhileOn()) {
            pauseForOwnerSpeechOfStaleBatch(batch.identityHash, batch.displayLabel, eventsAndCarried.filter { it.own }, currentTime)
            forgetSentBeforeUnanswered(batch.identityHash, events)
            return@phaseALock PhaseAResult.Step(DispatchStep.Finished(null))
        }
        // Só cria vínculo novo quando o cliente mandou texto: contatos que enviam só mídia/reação não podem ocupar o teto de 100 desconhecidos.
        // Conversa já conhecida continua atualizando nome/lastSeenAt; fala do dono sem vínculo continua pausando dentro da transação.
        val needsObserve = wasEnabled && (events.any { !it.own && !it.media } || bindings.get(batch.identityHash) != null)
        if (needsObserve) {
            val fonte = precisaLerAgendaParaReconhecer(db, batch.identityHash, batch.displayLabel)
            if (fonte != null) {
                return@phaseALock PhaseAResult.ReadAgenda(
                    capturedEpoch = capturedEpoch,
                    fonte = fonte,
                    currentTime = currentTime,
                    blindFrom = blindFrom,
                    blindUntil = blindUntil,
                    blindOverdueEvents = blindOverdueEvents,
                    oldestAnsweredClient = oldestAnsweredClient,
                    events = events,
                    carriedOwn = carriedOwn,
                    eventsAndCarried = eventsAndCarried,
                    expiredOutboxIds = expiredOutboxIds,
                    wasEnabled = wasEnabled,
                    bindings = bindings,
                    observedLeftWaiting = observedLeftWaiting,
                    labelBlockedClientId = { labelBlockedClientId },
                    labelBlockedConfirmations = { labelBlockedConfirmations },
                )
            }
        }
        PhaseAResult.Step(
            continueAfterObserveCheck(
                capturedEpoch = capturedEpoch,
                batch = batch,
                carriedOwnEvents = carriedOwnEvents,
                carriedOwnPrecedence = carriedOwnPrecedence,
                currentTime = currentTime,
                blindFrom = blindFrom,
                blindUntil = blindUntil,
                blindOverdueEvents = blindOverdueEvents,
                oldestAnsweredClient = oldestAnsweredClient,
                events = events,
                carriedOwn = carriedOwn,
                eventsAndCarried = eventsAndCarried,
                expiredOutboxIds = expiredOutboxIds,
                wasEnabled = wasEnabled,
                needsObserve = needsObserve,
                agenda = null,
                bindings = bindings,
                observedLeftWaiting = observedLeftWaiting,
                labelBlockedClientId = { labelBlockedClientId },
                labelBlockedConfirmations = { labelBlockedConfirmations },
            ),
        )
            } ?: return@outerLock null

            var step: DispatchStep = when (phaseA) {
                is PhaseAResult.Step -> phaseA.step
                is PhaseAResult.ReadAgenda -> {
                    // A leitura da agenda roda fora de DataMaintenanceLock.processingMutex (mantendo processorMutex).
                    val agenda = lerFonteContatos(phaseA.fonte)
                    withProcessingSameEpoch(phaseA.capturedEpoch) {
                        if (!snapshotCurrent()) {
                            pauseForOwnerSpeechOfStaleBatch(
                                batch.identityHash,
                                batch.displayLabel,
                                phaseA.eventsAndCarried.filter { it.own },
                                phaseA.currentTime,
                            )
                            return@withProcessingSameEpoch DispatchStep.Finished(null)
                        }
                        settings?.releaseExpiredHourlyLimitPauseIfNeeded()
                        val recheckedEnabled = enabled()
                        if (!recheckedEnabled && listenerDroppedWhileOn()) {
                            pauseForOwnerSpeechOfStaleBatch(
                                batch.identityHash,
                                batch.displayLabel,
                                phaseA.eventsAndCarried.filter { it.own },
                                phaseA.currentTime,
                            )
                            return@withProcessingSameEpoch DispatchStep.Finished(null)
                        }
                        val recheckedNeedsObserve = recheckedEnabled && (
                            phaseA.events.any { !it.own && !it.media } ||
                                phaseA.bindings.get(batch.identityHash) != null
                            )
                        continueAfterObserveCheck(
                            capturedEpoch = phaseA.capturedEpoch,
                            batch = batch,
                            carriedOwnEvents = carriedOwnEvents,
                            carriedOwnPrecedence = carriedOwnPrecedence,
                            currentTime = phaseA.currentTime,
                            blindFrom = phaseA.blindFrom,
                            blindUntil = phaseA.blindUntil,
                            blindOverdueEvents = phaseA.blindOverdueEvents,
                            oldestAnsweredClient = phaseA.oldestAnsweredClient,
                            events = phaseA.events,
                            carriedOwn = phaseA.carriedOwn,
                            eventsAndCarried = phaseA.eventsAndCarried,
                            expiredOutboxIds = phaseA.expiredOutboxIds,
                            wasEnabled = recheckedEnabled,
                            needsObserve = recheckedNeedsObserve,
                            agenda = agenda,
                            bindings = phaseA.bindings,
                            observedLeftWaiting = phaseA.observedLeftWaiting,
                            labelBlockedClientId = phaseA.labelBlockedClientId,
                            labelBlockedConfirmations = phaseA.labelBlockedConfirmations,
                        )
                    } ?: return@outerLock null
                }
            }

            var result: SendResult? = null
            while (true) {
                step = when (val current = step) {
                    is DispatchStep.Finished -> {
                        result = current.result
                        break
                    }
                    is DispatchStep.NeedsPacing -> {
                        // Wait outside processingMutex (keeping processorMutex) and before claiming the outbox row
                        // so cancellation, maintenance, or returnToRobot never blocks on pacing sleep.
                        try {
                            replyPacing.beforeSend()
                        } catch (cancelled: CancellationException) {
                            withContext(NonCancellable) {
                                withProcessingSameEpoch(current.state.capturedEpoch) {
                                    handleDispatchCancellation(current.state, current.index, current.item, batch.identityHash)
                                }
                            }
                            throw cancelled
                        }
                        withProcessingSameEpoch(current.state.capturedEpoch) {
                            runDispatchLoop(
                                state = current.state,
                                conversationId = batch.identityHash,
                                startIndex = current.index,
                                checkingPostPacing = true,
                            )
                        } ?: return@outerLock null
                    }
                    is DispatchStep.NeedsDismissedCheck -> {
                        // notificationDismissed() pode esperar 1 s (stillGoneFromTray): roda fora de processingMutex.
                        val dismissed = if (current.insideCancellationGuard) {
                            try {
                                notificationDismissed()
                            } catch (cancelled: CancellationException) {
                                withContext(NonCancellable) {
                                    withProcessingSameEpoch(current.state.capturedEpoch) {
                                        handleDispatchCancellation(current.state, current.index, current.item, batch.identityHash)
                                    }
                                }
                                throw cancelled
                            }
                        } else {
                            notificationDismissed()
                        }
                        withProcessingSameEpoch(current.state.capturedEpoch) {
                            if (dismissed) {
                                recordDismissedConfirmationIfNeeded(
                                    current.state.expectedClient,
                                    current.state.items,
                                    current.index,
                                )
                            }
                            if (current.warnCancelledAfter) {
                                warnConfirmationsCancelledElsewhere(
                                    current.state.items,
                                    current.index,
                                    current.state.expectedClient,
                                    current.state.bookedSlots,
                                )
                            }
                            if (current.retryAt != null) {
                                pendingBackoffRetryAt = current.retryAt
                            }
                            DispatchStep.Finished(
                                if (current.useReturnResult) current.returnResult else current.state.finalResult,
                            )
                        } ?: return@outerLock null
                    }
                }
            }
            result
        }
    }

    private suspend fun <T : Any> withProcessingSameEpoch(
        capturedEpoch: Long,
        block: suspend () -> T,
    ): T? = DataMaintenanceLock.withProcessingIfIdle<T?> {
        if (DataMaintenanceLock.currentMaintenanceEpoch != capturedEpoch) return@withProcessingIfIdle null
        block()
    }

    private suspend fun continueAfterObserveCheck(
        capturedEpoch: Long,
        batch: OperationalBatch,
        carriedOwnEvents: List<OperationalEvent>,
        carriedOwnPrecedence: Map<String, Set<String>>,
        currentTime: Long,
        blindFrom: Long,
        blindUntil: Long,
        blindOverdueEvents: List<OperationalEvent>,
        oldestAnsweredClient: Long?,
        events: List<OperationalEvent>,
        carriedOwn: List<OperationalEvent>,
        eventsAndCarried: List<OperationalEvent>,
        expiredOutboxIds: Set<String>,
        wasEnabled: Boolean,
        needsObserve: Boolean,
        agenda: LeituraContatos?,
        bindings: ConversationBindings,
        observedLeftWaiting: MutableList<String>,
        labelBlockedClientId: () -> String?,
        labelBlockedConfirmations: () -> List<OutboxEntity>,
    ): DispatchStep {
        if (needsObserve) {
            runObserveWithLabelBlockDelivery(
                observe = { bindings.observeComAgenda(batch.identityHash, batch.displayLabel, currentTime, agenda) },
                observedLeftWaiting = observedLeftWaiting,
                labelBlockedClientId = labelBlockedClientId,
                labelBlockedConfirmations = labelBlockedConfirmations,
            )
        }
        // Avisos recolhidos DENTRO da transação e entregues só se ela gravar: lote desfeito (StaleBatchException) não avisa.
        val collectors = ContinueTxCollectors(observedLeftWaiting)
        val txContext = ContinueTxContext(
            batch = batch,
            currentTime = currentTime,
            blindUntil = blindUntil,
            oldestAnsweredClient = oldestAnsweredClient,
            events = events,
            carriedOwn = carriedOwn,
            carriedOwnPrecedence = carriedOwnPrecedence,
            eventsAndCarried = eventsAndCarried,
            expiredOutboxIds = expiredOutboxIds,
            wasEnabled = wasEnabled,
            bindings = bindings,
            outboxOwnCutoff = activeOwnSpeechCutoff(currentTime),
        )
        val outcome: TransactionOutcome = try {
            db.runCommittedTransaction<ContinueTxResult>(
                needsPostCommit = { txResult ->
                    txResult.expiredConfirmationIds.isNotEmpty() ||
                        txResult.droppedConfirmationIds.isNotEmpty() ||
                        txResult.unsentConfirmationIds.isNotEmpty() ||
                        txResult.ownerNotices.isNotEmpty() ||
                        (
                            settings != null && (
                                txResult.outcome == TransactionOutcome.GlobalQuotaPaused ||
                                    txResult.outcome is TransactionOutcome.ConversationQuotaPaused
                                )
                            )
                },
                postCommit = { txResult ->
                    runContinuePostCommit(batch.identityHash, txResult)
                },
            ) {
                collectors.clear()
                val txOutcome = evaluateContinueTransaction(txContext, collectors)
                collectors.toResult(txOutcome)
            }.outcome
        } catch (_: StaleBatchException) {
            collectors.clear()
            // A transação desfeita levou junto a pausa da fala da dona que estava nela. A fala é um fato que não depende de o lote
            // valer (a notificação sumiu no meio): sem gravá-la, uma queda do serviço (a fila é só RAM) deixa o robô responder
            // por cima da dona na próxima mensagem. É a mesma gravação do ramo "notificação já sumiu" mais acima.
            pauseForOwnerSpeechOfStaleBatch(batch.identityHash, batch.displayLabel, eventsAndCarried.filter { it.own }, currentTime)
            forgetSentBeforeUnanswered(batch.identityHash, events)
            TransactionOutcome.Nothing
        }

        // Avisos e efeitos de cota já rodaram no postCommit sob NonCancellable; aqui seguem apenas
        // fluxos que precisam continuar canceláveis (Silent, maybeCollectBlindOverdue e Dispatch).
        return when (outcome) {
            TransactionOutcome.Nothing -> {
                if (blindOverdueEvents.isNotEmpty() && events.none { !it.own && !it.media }) {
                    maybeCollectBlindOverdue(
                        batch = batch,
                        blindOverdueEvents = blindOverdueEvents,
                        carriedOwnEvents = carriedOwnEvents,
                        currentTime = currentTime,
                        blindFrom = blindFrom,
                        blindUntil = blindUntil,
                    )
                }
                DispatchStep.Finished(null)
            }
            is TransactionOutcome.Silent -> {
                recordSilence(outcome.reason)
                DispatchStep.Finished(null)
            }
            TransactionOutcome.GlobalQuotaPaused,
            is TransactionOutcome.ConversationQuotaPaused,
            -> DispatchStep.Finished(null)
            is TransactionOutcome.Dispatch -> {
                outcome.diagnosticReason?.let { recordSilence(it) }
                lastCarriedOutboxId = outcome.carriedOutboxId
                onDispatch(outcome.binding)
                val state = DispatchState(
                    capturedEpoch = capturedEpoch,
                    binding = outcome.binding,
                    items = outcome.items,
                    bookedSlots = outcome.bookedSlots,
                )
                runDispatchLoop(
                    state = state,
                    conversationId = batch.identityHash,
                    startIndex = 0,
                    checkingPostPacing = false,
                )
            }
        }
    }

    private suspend fun cancelAllPendingInTx(
        conversationId: String,
        collectors: ContinueTxCollectors,
    ) {
        val dao = db.dao()
        val unwarned = dao.pendingConfirmations(conversationId)
            .filter { settings?.isConfirmationWarningRecorded(it.id) != true }
        dao.cancelPendingOutbox(conversationId)
        if (unwarned.isNotEmpty()) {
            collectors.unsentConfirmationIds += unwarned.map { it.id }
            collectors.unsentConfirmationClientId = dao.messagingBinding(conversationId)?.clientId
                ?: dao.conversation(conversationId)?.clientId ?: ""
        }
    }

    private suspend fun evaluateContinueTransaction(
        ctx: ContinueTxContext,
        collectors: ContinueTxCollectors,
    ): TransactionOutcome {
        if (!snapshotCurrent()) throw StaleBatchException()
        val dao = db.dao()
        val conversationId = ctx.batch.identityHash
        val loadedBinding = ctx.bindings.get(conversationId)
        if (loadedBinding != null && loadedBinding.blocked) {
            return handleBlockedBindingInTx(ctx)
        }
        if (ctx.expiredOutboxIds.isNotEmpty()) {
            cancelExpiredOutboxInTx(ctx, loadedBinding, collectors)
        }
        // Pausa de 1 hora por conversa (fala do dono ou limite/anti-loop): retoma de forma preguiçosa na próxima mensagem,
        // a menos que o próprio lote traga uma fala NOVA do dono posterior a pausedAt e à geração atual (nesse caso, renova a hora).
        val expiredPause = loadedBinding != null &&
            pauseExpired(loadedBinding, ctx.currentTime, dao.conversation(conversationId))
        val canAutoResume = expiredPause && ctx.wasEnabled && enabledInTx()
        val autoResume = if (canAutoResume && loadedBinding != null) {
            resolveAutoResumeInTx(ctx, loadedBinding, collectors)
        } else {
            AutoResumeResult(loadedBinding, null)
        }
        val afterResumeBinding = autoResume.afterResumeBinding
        val initialClientId = afterResumeBinding?.clientId
        val missingLinkedClient = initialClientId != null && dao.client(initialClientId) == null
        val duplicateLinkedClient = initialClientId != null &&
            ctx.bindings.clientLinkedElsewhere(conversationId, initialClientId)
        val disabled = !(afterResumeBinding == null || afterResumeBinding.paused || missingLinkedClient || duplicateLinkedClient) &&
            !enabledInTx()
        // Queda do ouvinte dentro da transação não é desligamento: desfaz o lote sem queimar a mensagem nem cancelar a fila.
        // Pausa já vencida que não pôde voltar porque o ouvinte caiu agora há pouco: também não é desligamento.
        if ((disabled || (expiredPause && !canAutoResume)) && listenerDroppedWhileOnInTransaction()) {
            throw StaleBatchException()
        }
        val initialBinding = if (afterResumeBinding != null) {
            ctx.bindings.pullBackFutureMarksIfNeeded(afterResumeBinding, ctx.currentTime) ?: afterResumeBinding
        } else {
            null
        }
        // No lote em que automationSince veio do futuro e foi puxado para 5 min, a fala do dono dos últimos 60 min continua valendo.
        val ownAutomationSince = maxOf(
            afterResumeBinding?.let { effectiveOwnClockMark(it.automationSince, ctx.currentTime) } ?: 0L,
            ctx.outboxOwnCutoff,
        )
        if (initialBinding == null || initialBinding.paused || missingLinkedClient || duplicateLinkedClient || disabled) {
            return handleInactiveOrPausedBindingInTx(
                ctx = ctx,
                initialBinding = initialBinding,
                afterResumePausedAt = afterResumeBinding?.pausedAt ?: 0L,
                missingLinkedClient = missingLinkedClient,
                duplicateLinkedClient = duplicateLinkedClient,
                disabled = disabled,
                ownAutomationSince = ownAutomationSince,
                collectors = collectors,
            )
        }
        val ownResult = evaluateOwnAndSuppressedInTx(
            ctx = ctx,
            initialBinding = initialBinding,
            afterResumePausedAt = afterResumeBinding?.pausedAt ?: 0L,
            ownAutomationSince = ownAutomationSince,
            initialSuppressedExpiredOwnExpiry = autoResume.suppressedExpiredOwnExpiry,
            collectors = collectors,
        )
        val ownState = when (ownResult) {
            is OwnAndSuppressedResult.Stop -> return ownResult.outcome
            is OwnAndSuppressedResult.Continue -> ownResult
        }
        val classified = classifyInboundEventsInTx(
            ctx = ctx,
            initialBinding = ownState.binding,
            suppressedByExpiredOwnEvents = ownState.suppressedByExpiredOwnEvents,
            suppressedByExpiredOwnKeys = ownState.suppressedByExpiredOwnKeys,
        )
        if (classified.eligibleInbound.isEmpty()) {
            return resolveNoEligibleInboundInTx(
                ctx = ctx,
                initialBinding = ownState.binding,
                classified = classified,
                newOwnEcho = ownState.newOwnEcho,
                collectors = collectors,
            )
        }
        return resolveEligibleInboundInTx(
            ctx = ctx,
            initialBinding = ownState.binding,
            classified = classified,
            collectors = collectors,
        )
    }

    private suspend fun handleBlockedBindingInTx(ctx: ContinueTxContext): TransactionOutcome {
        val dao = db.dao()
        dao.cancelPendingOutbox(ctx.batch.identityHash)
        var newInbound = false
        for (event in ctx.eventsAndCarried) {
            if (dao.insertEvent(InboundEventEntity(event.eventKey, ctx.currentTime)) != -1L && !event.own) {
                if (clientSpoke(event)) dao.forgetOutboxSentAt(ctx.batch.identityHash)
                if (!event.media) newInbound = true
            }
        }
        return if (newInbound) {
            TransactionOutcome.Silent("Conversa bloqueada; o robô não responde")
        } else {
            TransactionOutcome.Nothing
        }
    }

    private suspend fun cancelExpiredOutboxInTx(
        ctx: ContinueTxContext,
        loadedBinding: ConversationBinding?,
        collectors: ContinueTxCollectors,
    ) {
        val dao = db.dao()
        val conversationId = ctx.batch.identityHash
        val cancelledExpiredIds = mutableListOf<String>()
        for (row in dao.pendingConfirmations(conversationId)) {
            if (row.id in ctx.expiredOutboxIds &&
                dao.cancelOutboxById(row.id) == 1 &&
                settings?.isConfirmationWarningRecorded(row.id) != true
            ) {
                cancelledExpiredIds += row.id
            }
        }
        if (cancelledExpiredIds.isNotEmpty()) {
            collectors.expiredConfirmationIds += cancelledExpiredIds
            collectors.expiredConfirmationClientId = loadedBinding?.clientId
                ?: dao.conversation(conversationId)?.clientId ?: ""
        }
    }

    private suspend fun resolveAutoResumeInTx(
        ctx: ContinueTxContext,
        loadedBinding: ConversationBinding,
        collectors: ContinueTxCollectors,
    ): AutoResumeResult {
        val dao = db.dao()
        val conversationId = ctx.batch.identityHash
        val currentTime = ctx.currentTime
        var suppressedExpiredOwnExpiry: Long? = null
        val ownerSpeechCutoff = maxOf(
            effectiveOwnClockMark(loadedBinding.pausedAt, currentTime),
            effectiveOwnClockMark(loadedBinding.automationSince, currentTime),
            ctx.outboxOwnCutoff,
        )
        val ownSpeechCandidates = ctx.eventsAndCarried.filter { event ->
            event.own &&
                event.timestamp > ownerSpeechCutoff &&
                (currentTime - event.timestamp < PAUSE_AUTO_RESUME_MS ||
                    (ctx.oldestAnsweredClient != null &&
                        event.timestamp <= ctx.blindUntil &&
                        ctx.oldestAnsweredClient - event.timestamp < PAUSE_AUTO_RESUME_MS))
        }
        val seenOwnKeys = if (ownSpeechCandidates.isEmpty()) {
            emptySet()
        } else {
            loadInboundReceivedAtByKeys(db, ownSpeechCandidates.map { it.eventKey }).keys
        }
        val unseenCandidateOwn = ownSpeechCandidates.filter { it.eventKey !in seenOwnKeys }
        val newOwnSpeech = unseenCandidateOwn.filter { isHumanOwnSpeech(conversationId, it) }
        val maxNewOwnAt = newOwnSpeech.maxOfOrNull { it.timestamp }
        val expiredOwnExpiry = if (
            maxNewOwnAt != null &&
            currentTime - maxNewOwnAt >= PAUSE_AUTO_RESUME_MS
        ) {
            if (maxNewOwnAt <= Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS) {
                maxNewOwnAt + PAUSE_AUTO_RESUME_MS
            } else {
                Long.MAX_VALUE
            }
        } else {
            null
        }
        val resumeFloor = if (
            currentTime <= Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS &&
            loadedBinding.automationSince > currentTime + FUTURE_GENERATION_TOLERANCE_MS
        ) {
            0L
        } else {
            loadedBinding.automationSince
        }
        val hasClientAfterExpiredOwn = expiredOwnExpiry != null &&
            ctx.events.any { !it.own && !it.media && it.timestamp > resumeFloor && it.timestamp >= expiredOwnExpiry }
        val hasNewOwnerSpeech = newOwnSpeech.isNotEmpty() && !hasClientAfterExpiredOwn
        if (hasClientAfterExpiredOwn) {
            if (!snapshotCurrent()) throw StaleBatchException()
            for (event in unseenCandidateOwn) {
                dao.insertEvent(InboundEventEntity(event.eventKey, currentTime))
            }
            dao.forgetOutboxSentAt(conversationId)
            suppressedExpiredOwnExpiry = expiredOwnExpiry
        }
        // A volta cancela a fila: confirmação de horário que sobrou nela avisa o dono antes de sumir.
        if (!hasNewOwnerSpeech) cancelAllPendingInTx(conversationId, collectors)
        val afterResume = if (!hasNewOwnerSpeech && ctx.bindings.autoResumeIfExpired(conversationId, currentTime)) {
            collectors.ownerNotices += OwnerNotice.LeftWaiting(conversationId, resetThrottle = true)
            ctx.bindings.get(conversationId)
        } else {
            loadedBinding
        }
        return AutoResumeResult(afterResume, suppressedExpiredOwnExpiry)
    }

    private suspend fun handleInactiveOrPausedBindingInTx(
        ctx: ContinueTxContext,
        initialBinding: ConversationBinding?,
        afterResumePausedAt: Long,
        missingLinkedClient: Boolean,
        duplicateLinkedClient: Boolean,
        disabled: Boolean,
        ownAutomationSince: Long,
        collectors: ContinueTxCollectors,
    ): TransactionOutcome {
        val dao = db.dao()
        val conversationId = ctx.batch.identityHash
        val currentTime = ctx.currentTime
        if (!snapshotCurrent()) throw StaleBatchException()
        cancelAllPendingInTx(conversationId, collectors)
        var ownSeen = false
        var ownSpeechAt = 0L
        var newInbound = false
        for (event in ctx.eventsAndCarried) {
            if (dao.insertEvent(InboundEventEntity(event.eventKey, currentTime)) != -1L) {
                if (event.own) {
                    if (event.timestamp > ownAutomationSince &&
                        isHumanOwnSpeech(conversationId, event)
                    ) {
                        ownSeen = true
                        ownSpeechAt = maxOf(ownSpeechAt, event.timestamp)
                        dao.forgetOutboxSentAt(conversationId)
                    }
                } else {
                    if (clientSpoke(event)) dao.forgetOutboxSentAt(conversationId)
                    if (!event.media) newInbound = true
                }
            }
        }
        if (initialBinding != null) {
            when {
                // Cliente ligado a duas conversas pausa sem prazo, mesmo que o dono também tenha falado agora.
                duplicateLinkedClient -> ctx.bindings.pause(conversationId, now = 0L)
                // Usa pausedAt de antes do pull-back para a fala nova do dono contar da hora dela, não de currentTime.
                ownSeen -> ctx.bindings.pause(
                    conversationId,
                    now = ownPauseAt(ownSpeechAt, currentTime, afterResumePausedAt),
                )
            }
        }
        // Sem vínculo ainda (robô desligado/pausado não registra contato novo) mas o dono falou: o evento acabou de ir
        // para inbound_events e não volta; sem o vínculo já pausado o robô responderia na próxima mensagem.
        if (ownSeen && initialBinding == null) {
            dao.saveMessagingBinding(ownerPausedBinding(conversationId, ctx.batch.displayLabel, ownSpeechAt, currentTime))
        }
        val silenceReason = when {
            duplicateLinkedClient && (newInbound || (initialBinding != null && !initialBinding.paused)) ->
                "Cliente ligado a mais de uma conversa; o robô pausou por segurança"
            missingLinkedClient && newInbound ->
                "Vínculo da conversa sem cliente cadastrado; o robô não respondeu"
            ownSeen && initialBinding != null && !initialBinding.paused ->
                "Você respondeu nesta conversa; o robô volta nela 1 hora depois da sua última mensagem"
            (disabled || !ctx.wasEnabled) && newInbound ->
                "Robô desligado; não respondeu"
            initialBinding?.paused == true && newInbound ->
                "Conversa com você; o robô volta 1 hora depois da sua última mensagem, ou quando você devolver"
            initialBinding == null && newInbound ->
                "Conversa sem vínculo disponível; o robô não respondeu"
            else -> null
        }
        return silenceReason?.let(TransactionOutcome::Silent) ?: TransactionOutcome.Nothing
    }

    private suspend fun evaluateOwnAndSuppressedInTx(
        ctx: ContinueTxContext,
        initialBinding: ConversationBinding,
        afterResumePausedAt: Long,
        ownAutomationSince: Long,
        initialSuppressedExpiredOwnExpiry: Long?,
        collectors: ContinueTxCollectors,
    ): OwnAndSuppressedResult {
        val dao = db.dao()
        val conversationId = ctx.batch.identityHash
        val currentTime = ctx.currentTime
        var suppressedExpiredOwnExpiry = initialSuppressedExpiredOwnExpiry
        var binding = initialBinding
        // Check the entire batch before any provisional client or booking transition, even when a confirmation precedes the own message.
        // An own event may only become visible after a newer inbound event; the inbound watermark must not hide it.
        var unseenOwn = false
        var unseenOwnAt = 0L
        var newOwnEcho = false
        for (event in ctx.eventsAndCarried.filter { it.own && it.timestamp > ownAutomationSince }) {
            if (dao.insertEvent(InboundEventEntity(event.eventKey, currentTime)) != -1L) {
                if (isHumanOwnSpeech(conversationId, event)) {
                    unseenOwn = true
                    unseenOwnAt = maxOf(unseenOwnAt, event.timestamp)
                } else {
                    newOwnEcho = true
                }
            }
        }
        if (unseenOwn) {
            dao.forgetOutboxSentAt(conversationId)
            val withinPause = currentTime - unseenOwnAt < PAUSE_AUTO_RESUME_MS
            val ownExpiry = if (unseenOwnAt <= Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS) {
                unseenOwnAt + PAUSE_AUTO_RESUME_MS
            } else {
                Long.MAX_VALUE
            }
            val hasClientAfterOwn = !withinPause &&
                ctx.events.any { !it.own && !it.media && it.timestamp > initialBinding.automationSince && it.timestamp >= ownExpiry }
            if (withinPause || !hasClientAfterOwn) {
                if (!snapshotCurrent()) throw StaleBatchException()
                cancelAllPendingInTx(conversationId, collectors)
                ctx.bindings.pause(conversationId, now = ownPauseAt(unseenOwnAt, currentTime, afterResumePausedAt))
                return OwnAndSuppressedResult.Stop(
                    TransactionOutcome.Silent(
                        "Você respondeu nesta conversa; o robô volta nela 1 hora depois da sua última mensagem",
                    ),
                )
            }
            suppressedExpiredOwnExpiry = maxOf(suppressedExpiredOwnExpiry ?: Long.MIN_VALUE, ownExpiry)
            // O cliente esperava atendente e a dona já respondeu (e a hora dela já passou): a espera acabou. Faz a pausa e a
            // volta de uma vez, senão a sessão HUMAN ficaria presa, prometendo uma resposta que o cliente já teve.
            if (dao.conversation(conversationId)?.step == "HUMAN") {
                if (!snapshotCurrent()) throw StaleBatchException()
                cancelAllPendingInTx(conversationId, collectors)
                ctx.bindings.pause(conversationId, now = ownPauseAt(unseenOwnAt, currentTime, afterResumePausedAt))
                val resumed = ctx.bindings.autoResumeIfExpired(conversationId, currentTime)
                val current = ctx.bindings.get(conversationId)
                if (!resumed || current == null) {
                    return OwnAndSuppressedResult.Stop(
                        TransactionOutcome.Silent(
                            "Você respondeu nesta conversa; o robô volta nela 1 hora depois da sua última mensagem",
                        ),
                    )
                }
                collectors.ownerNotices += OwnerNotice.LeftWaiting(conversationId, resetThrottle = true)
                binding = current
            }
        }
        // Se uma fala humana expirada (>= 60 min) veio junto de cliente pós-expiração, consome apenas os textos
        // cobertos pela pausa dela (e cancela só eventual confirmação deles), deixando o cliente pós-expiração seguir.
        val suppressedByExpiredOwnEvents = suppressedExpiredOwnExpiry?.let { expiry ->
            ctx.events.filter { !it.own && !it.media && it.timestamp < expiry }
        }.orEmpty()
        val suppressedByExpiredOwnKeys = suppressedByExpiredOwnEvents.mapTo(HashSet()) { it.eventKey }
        if (suppressedByExpiredOwnKeys.isNotEmpty()) {
            if (!snapshotCurrent()) throw StaleBatchException()
            // Persiste E1 na mesma transação que own: mesmo se a cota rejeitar (REJECTED) depois, E1 não volta no próximo turno.
            for (event in suppressedByExpiredOwnEvents) {
                dao.insertEvent(InboundEventEntity(event.eventKey, currentTime))
            }
            dao.forgetOutboxSentAt(conversationId)
            val suppressedOutboxIds = suppressedByExpiredOwnKeys.mapTo(HashSet()) { "reply:$it" }
            val pendingToCancel = dao.pendingConfirmations(conversationId)
                .filter { it.id in suppressedOutboxIds }
            if (pendingToCancel.isNotEmpty()) {
                val cancelledIds = mutableListOf<String>()
                for (row in pendingToCancel) {
                    if (dao.cancelOutboxById(row.id) == 1 &&
                        settings?.isConfirmationWarningRecorded(row.id) != true
                    ) {
                        cancelledIds += row.id
                    }
                }
                if (cancelledIds.isNotEmpty()) {
                    collectors.unsentConfirmationIds += cancelledIds
                    collectors.unsentConfirmationClientId = initialBinding.clientId
                        ?: dao.conversation(conversationId)?.clientId ?: ""
                }
            }
        }
        return OwnAndSuppressedResult.Continue(
            binding = binding,
            newOwnEcho = newOwnEcho,
            suppressedByExpiredOwnEvents = suppressedByExpiredOwnEvents,
            suppressedByExpiredOwnKeys = suppressedByExpiredOwnKeys,
        )
    }

    private suspend fun classifyInboundEventsInTx(
        ctx: ContinueTxContext,
        initialBinding: ConversationBinding,
        suppressedByExpiredOwnEvents: List<OperationalEvent>,
        suppressedByExpiredOwnKeys: Set<String>,
    ): ClassifiedInbound {
        // Same-timestamp messages (WhatsApp may truncate timestamps to whole seconds) stay eligible only when
        // another already-seen inbound event with the same timestamp is still in the batch; otherwise a new key
        // at lastProcessedAt is an in-place edit or deletion of the last message and is recorded as seen and ignored.
        // An inbound text repeating the immediately previous customer text without a robot reply in between
        // (no own echo between them, and previous was either unseen in this batch or still PENDING in outbox)
        // is also recorded as seen and ignored so duplicate taps never trigger a second reply.
        val conversationId = ctx.batch.identityHash
        val inboundInWindow = ctx.events.filter {
            !it.own && it.eventKey !in suppressedByExpiredOwnKeys && it.timestamp > initialBinding.automationSince
        }
        val seenInboundKeys = loadInboundReceivedAtByKeys(db, inboundInWindow.map { it.eventKey }).keys
        val seenOutboxById = loadOutboxByIds(
            db,
            inboundInWindow.asSequence()
                .filter { it.eventKey in seenInboundKeys && !it.media && normalizeRepeatBody(it.body).isNotEmpty() }
                .map { "reply:${it.eventKey}" }
                .toList(),
        )
        val seenInboundTimestamps = inboundInWindow.asSequence()
            .filter { it.eventKey in seenInboundKeys }
            .map { it.timestamp }
            .toSet()
        val ownInEvents = ctx.events.withIndex()
            .filter { it.value.own && it.value.timestamp > initialBinding.automationSince }
        val ownInCarried = ctx.carriedOwn.filter { it.timestamp > initialBinding.automationSince }
        fun hasOwnBetween(prev: OperationalEvent, prevIdx: Int, curr: OperationalEvent, currIdx: Int): Boolean {
            val inBatch = ownInEvents.any { (ownIdx, own) ->
                (own.timestamp > prev.timestamp || (own.timestamp == prev.timestamp && ownIdx > prevIdx)) &&
                    (own.timestamp < curr.timestamp || (own.timestamp == curr.timestamp && ownIdx < currIdx))
            }
            if (inBatch) return true
            return ownInCarried.any { own ->
                val preceded = ctx.carriedOwnPrecedence[own.eventKey]
                if (preceded != null) {
                    val afterPrev = own.timestamp > prev.timestamp ||
                        (own.timestamp == prev.timestamp && prev.eventKey in preceded)
                    val beforeCurr = own.timestamp < curr.timestamp ||
                        (own.timestamp == curr.timestamp && curr.eventKey !in preceded)
                    afterPrev && beforeCurr
                } else {
                    // Fallback legado (cache restaurado ou chamador sem metadado): exige segundos distintos e eco no intervalo inclusivo prev..curr; ver OwnInCarriedRepeat05100Test.
                    prev.timestamp < curr.timestamp && own.timestamp in prev.timestamp..curr.timestamp
                }
            }
        }
        val ignoredInbound = suppressedByExpiredOwnEvents.toMutableList()
        val repeatedInbound = mutableListOf<OperationalEvent>()
        val eligibleInbound = mutableListOf<OperationalEvent>()
        var prevCustomer: OperationalEvent? = null
        var prevCustomerIdx = -1
        var prevAwaitingReply = false
        for ((eventIdx, event) in ctx.events.withIndex()) {
            if (event.own || event.eventKey in suppressedByExpiredOwnKeys || event.timestamp <= initialBinding.automationSince) continue
            val normalizedBody = if (event.media) "" else normalizeRepeatBody(event.body)
            if (event.eventKey in seenInboundKeys) {
                if (event.media || normalizedBody.isEmpty()) {
                    prevCustomer = null
                    prevCustomerIdx = -1
                    prevAwaitingReply = false
                } else {
                    val outbox = seenOutboxById["reply:${event.eventKey}"]
                        ?.takeIf { it.conversationId == conversationId }
                    val prior = prevCustomer
                    val continuedPendingRepeat = outbox == null &&
                        prior != null &&
                        prevAwaitingReply &&
                        normalizeRepeatBody(prior.body) == normalizedBody &&
                        !hasOwnBetween(prior, prevCustomerIdx, event, eventIdx)
                    prevCustomer = event
                    prevCustomerIdx = eventIdx
                    prevAwaitingReply = (outbox?.state == "PENDING" && outbox.attempts < 3) || continuedPendingRepeat
                }
                continue
            }
            if (event.media) {
                ignoredInbound += event
                prevCustomer = null
                prevCustomerIdx = -1
                prevAwaitingReply = false
                continue
            }
            if (event.timestamp < initialBinding.lastProcessedAt) continue
            if (event.timestamp == initialBinding.lastProcessedAt && event.timestamp !in seenInboundTimestamps) {
                ignoredInbound += event
                prevCustomer = null
                prevCustomerIdx = -1
                prevAwaitingReply = false
                continue
            }
            val prior = prevCustomer
            val isUnansweredRepeat = normalizedBody.isNotEmpty() &&
                prior != null &&
                prevAwaitingReply &&
                normalizeRepeatBody(prior.body) == normalizedBody &&
                !hasOwnBetween(prior, prevCustomerIdx, event, eventIdx)
            if (isUnansweredRepeat) {
                ignoredInbound += event
                repeatedInbound += event
                prevCustomer = event
                prevCustomerIdx = eventIdx
                continue
            }
            eligibleInbound += event
            if (normalizedBody.isNotEmpty()) {
                prevCustomer = event
                prevCustomerIdx = eventIdx
                prevAwaitingReply = true
            } else {
                prevCustomer = null
                prevCustomerIdx = -1
                prevAwaitingReply = false
            }
        }
        return ClassifiedInbound(
            inboundInWindow = inboundInWindow,
            ignoredInbound = ignoredInbound,
            repeatedInbound = repeatedInbound,
            eligibleInbound = eligibleInbound,
            suppressedByExpiredOwnKeys = suppressedByExpiredOwnKeys,
        )
    }

    private suspend fun resolveNoEligibleInboundInTx(
        ctx: ContinueTxContext,
        initialBinding: ConversationBinding,
        classified: ClassifiedInbound,
        newOwnEcho: Boolean,
        collectors: ContinueTxCollectors,
    ): TransactionOutcome {
        val dao = db.dao()
        val conversationId = ctx.batch.identityHash
        val currentTime = ctx.currentTime
        val existingClient = initialBinding.clientId
        if (existingClient == null) {
            recordIgnoredInbound(conversationId, classified.ignoredInbound, currentTime)
            return TransactionOutcome.Nothing
        }
        val nextProcessedAt = if (classified.repeatedInbound.isNotEmpty()) {
            maxOf(initialBinding.lastProcessedAt, classified.repeatedInbound.maxOf { it.timestamp })
        } else {
            initialBinding.lastProcessedAt
        }
        val advancedBinding = if (nextProcessedAt > initialBinding.lastProcessedAt) {
            initialBinding.copy(lastProcessedAt = nextProcessedAt)
        } else {
            null
        }
        val effectiveBinding = advancedBinding ?: initialBinding
        val inboundEvents = classified.inboundInWindow.filter { !it.media }
        val batchOutboxIds = inboundEvents.asSequence().map { "reply:${it.eventKey}" }.toSet()
        val latestInbound = inboundEvents.lastOrNull()
        val confirmationsOnly = if (latestInbound == null || latestInbound.timestamp != effectiveBinding.lastProcessedAt) {
            val fallback = checkNoEligibleAfterWatermarkInTx(
                ctx = ctx,
                existingClient = existingClient,
                effectiveBinding = effectiveBinding,
                advancedBinding = advancedBinding,
                initialAutomationSince = initialBinding.automationSince,
                inboundInWindow = classified.inboundInWindow,
                ignoredInbound = classified.ignoredInbound,
                batchOutboxIds = batchOutboxIds,
                latestInbound = latestInbound,
                collectors = collectors,
            )
            if (!fallback.proceed || latestInbound == null) return TransactionOutcome.Nothing
            fallback.confirmationsOnly
        } else {
            false
        }
        val requiredLatestInbound = latestInbound ?: return TransactionOutcome.Nothing
        val shouldResetBackoff = resetBackoffOnEmpty || classified.ignoredInbound.isNotEmpty() || newOwnEcho
        val session = dao.conversation(conversationId)
        val stillWaitingForBarber = session?.let { it.step == "HUMAN" && !it.paused } == true
        val activePromptSession = session != null && !session.paused && session.step != "HUMAN"
        val pendingResult = collectNoEligiblePendingRowsInTx(
            conversationId = conversationId,
            existingClient = existingClient,
            batchOutboxIds = batchOutboxIds,
            latestInbound = requiredLatestInbound,
            confirmationsOnly = confirmationsOnly,
            stillWaitingForBarber = stillWaitingForBarber,
            activePromptSession = activePromptSession,
            collectors = collectors,
        )
        val pendingRows = pendingResult.pendingRows
        if (pendingRows.isEmpty()) {
            recordIgnoredInbound(conversationId, classified.ignoredInbound, currentTime, advancedBinding)
            return TransactionOutcome.Nothing
        }
        val bodiesById = pendingRows.associate { (row, _) -> row.id to row.body }
        val rawItems = pendingRows.map { (row, isConfirmation) ->
            DispatchItem(row.id, isConfirmation = isConfirmation, isNotice = HumanWaiting.isNotice(row.deduplicationKey))
        }
        val (dispatchItems, uncombinableConfirmationIds) = if (stillWaitingForBarber) {
            confirmationsInsideNotice(rawItems, bodiesById)
        } else {
            CombinedNoticeOutcome(rawItems, emptyList())
        }
        if (dispatchItems.isEmpty()) {
            recordIgnoredInbound(conversationId, classified.ignoredInbound, currentTime, advancedBinding)
            cancelUncombinableConfirmationsInTx(uncombinableConfirmationIds, existingClient, collectors)
            return TransactionOutcome.Nothing
        }
        if (!snapshotCurrent()) throw StaleBatchException()
        val quota = settings?.checkOperationalQuota(conversationId, currentTime, initialBinding.automationSince)
            ?: OperationalQuotaResult.ALLOWED
        return when (quota) {
            OperationalQuotaResult.ALLOWED -> {
                recordIgnoredInbound(conversationId, classified.ignoredInbound, currentTime, advancedBinding)
                cancelUncombinableConfirmationsInTx(uncombinableConfirmationIds, existingClient, collectors)
                val idsToDispatch = buildSet {
                    for (item in dispatchItems) {
                        add(item.outboxId)
                        addAll(item.confirmationIds)
                    }
                }
                for ((row, _) in pendingRows) {
                    if (row.id in idsToDispatch && shouldResetBackoff && row.nextAttemptAt != 0L) {
                        dao.resetPendingOutboxBackoff(row.id)
                    }
                }
                TransactionOutcome.Dispatch(
                    binding = effectiveBinding.copy(clientId = existingClient),
                    items = dispatchItems,
                    carriedOutboxId = pendingResult.carriedRetryId,
                    bookedSlots = snapshotBookedSlots(dispatchItems),
                )
            }
            OperationalQuotaResult.CONVERSATION_MINUTE_LIMIT,
            OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT -> {
                recordIgnoredInbound(conversationId, classified.ignoredInbound, currentTime)
                pauseForConversationQuota(effectiveBinding, currentTime)
                cancelAllPendingInTx(conversationId, collectors)
                TransactionOutcome.ConversationQuotaPaused(quota, effectiveBinding.automationSince)
            }
            OperationalQuotaResult.GLOBAL_HOURLY_LIMIT -> {
                recordIgnoredInbound(conversationId, classified.ignoredInbound, currentTime, advancedBinding)
                TransactionOutcome.GlobalQuotaPaused
            }
            OperationalQuotaResult.REJECTED ->
                TransactionOutcome.Silent("Limite temporário de envio; o robô não respondeu")
        }
    }

    private suspend fun checkNoEligibleAfterWatermarkInTx(
        ctx: ContinueTxContext,
        existingClient: String,
        effectiveBinding: ConversationBinding,
        advancedBinding: ConversationBinding?,
        initialAutomationSince: Long,
        inboundInWindow: List<OperationalEvent>,
        ignoredInbound: List<OperationalEvent>,
        batchOutboxIds: Set<String>,
        latestInbound: OperationalEvent?,
        collectors: ContinueTxCollectors,
    ): WatermarkFallbackResult {
        val dao = db.dao()
        val conversationId = ctx.batch.identityHash
        recordIgnoredInbound(conversationId, ignoredInbound, ctx.currentTime, advancedBinding)
        // Confirmação de horário já gravado cuja mensagem de origem segue intacta na notificação: sai mesmo quando um
        // balão POSTERIOR foi apagado (toque duplo e o 2º apagado). Só confirmações: o prompt do balão velho pode já
        // não casar com o estado da conversa.
        var confirmationsOnly = false
        // O balão mais novo foi apagado (ou virou mídia), mas a resposta pendente de um balão que SOBROU na notificação
        // ainda vale (a do último balão ou, se ele não criou linha própria, a de um anterior que o engoliu). Se a linha
        // do último balão que sobrou já existe e não está PENDING, nada sai.
        var survivorRetry = false
        // Balão de confirmação apagado (vira mídia/placeholder no mesmo segundo) ou substituído só por mídia.
        val latestSeenTimestamp = inboundInWindow.lastOrNull()?.timestamp
        val withinWatermark = latestSeenTimestamp != null && latestSeenTimestamp >= effectiveBinding.lastProcessedAt
        // Caminho frio: quando a mensagem regular posterior que avançou lastProcessedAt já expirou aos 30 min
        // mas segue no lote e em inbound_events, permite reenviar somente confirmação pendente nascida no escuro
        // (nunca habilita survivorRetry de prompt antigo).
        val hasExpiredSeenAfterWatermark = if (latestSeenTimestamp != null && latestSeenTimestamp < effectiveBinding.lastProcessedAt) {
            val answerableKeys = ctx.events.mapTo(HashSet()) { it.eventKey }
            val expiredCandidateKeys = ctx.batch.events.asSequence()
                .filter {
                    !it.own &&
                        it.eventKey !in answerableKeys &&
                        it.timestamp >= effectiveBinding.lastProcessedAt &&
                        it.timestamp > initialAutomationSince
                }
                .map { it.eventKey }
                .toList()
            expiredCandidateKeys.isNotEmpty() &&
                loadInboundReceivedAtByKeys(db, expiredCandidateKeys).isNotEmpty()
        } else {
            false
        }
        if (withinWatermark || hasExpiredSeenAfterWatermark) {
            val confirmationResult = eligiblePendingConfirmations(conversationId, batchOutboxIds)
            if (confirmationResult.cancelledUnwarnedIds.isNotEmpty()) {
                if (!snapshotCurrent()) throw StaleBatchException()
                collectors.droppedConfirmationIds += confirmationResult.cancelledUnwarnedIds
                collectors.droppedConfirmationClientId = existingClient
            }
            confirmationsOnly = confirmationResult.eligible.isNotEmpty()
            if (withinWatermark && !confirmationsOnly && latestInbound != null) {
                val latestOutbox = dao.outboxMessage("reply:${latestInbound.eventKey}")
                    ?.takeIf { it.conversationId == conversationId }
                survivorRetry = if (latestOutbox != null) {
                    latestOutbox.state == "PENDING" && latestOutbox.attempts < 3
                } else {
                    dao.pendingOutboxForConversation(conversationId).any {
                        it.state == "PENDING" &&
                            it.attempts < 3 &&
                            !it.deduplicationKey.startsWith(PersistentConversationCoordinator.CONFIRMATION_DEDUP_PREFIX) &&
                            it.id in batchOutboxIds
                    }
                }
            }
        }
        return if ((!confirmationsOnly && !survivorRetry) || latestInbound == null) {
            WatermarkFallbackResult(proceed = false, confirmationsOnly = false)
        } else {
            WatermarkFallbackResult(proceed = true, confirmationsOnly = confirmationsOnly)
        }
    }

    private suspend fun collectNoEligiblePendingRowsInTx(
        conversationId: String,
        existingClient: String,
        batchOutboxIds: Set<String>,
        latestInbound: OperationalEvent,
        confirmationsOnly: Boolean,
        stillWaitingForBarber: Boolean,
        activePromptSession: Boolean,
        collectors: ContinueTxCollectors,
    ): PendingRowsResult {
        val dao = db.dao()
        var carriedRetryId: String? = null
        val confirmationResult = eligiblePendingConfirmations(conversationId, batchOutboxIds)
        if (confirmationResult.cancelledUnwarnedIds.isNotEmpty()) {
            if (!snapshotCurrent()) throw StaleBatchException()
            collectors.droppedConfirmationIds += confirmationResult.cancelledUnwarnedIds
            collectors.droppedConfirmationClientId = existingClient
        }
        val pendingRows = buildList<Pair<OutboxEntity, Boolean>> {
            for (confirmation in confirmationResult.eligible) {
                add(confirmation to true)
            }
            if (confirmationsOnly) {
                // Aviso do pedido de atendente ainda pendente (a conversa já está em HUMAN): sai com a confirmação.
                // Só o aviso; o prompt de um balão velho pode já não casar com o estado da conversa.
                if (stillWaitingForBarber) {
                    dao.pendingOutboxForConversation(conversationId)
                        .lastOrNull { HumanWaiting.isNotice(it.deduplicationKey) && it.attempts < 3 }
                        ?.let { notice ->
                            if (none { it.first.id == notice.id }) add(notice to false)
                        }
                }
                return@buildList
            }
            val latestOutboxId = "reply:${latestInbound.eventKey}"
            val pendingPrompt = dao.outboxMessage(latestOutboxId)
                ?.takeIf { it.conversationId == conversationId && it.state == "PENDING" && it.attempts < 3 }
                ?: dao.pendingOutboxForConversation(conversationId)
                    .lastOrNull {
                        !it.deduplicationKey.startsWith(PersistentConversationCoordinator.CONFIRMATION_DEDUP_PREFIX) &&
                            it.id in batchOutboxIds &&
                            it.attempts < 3
                    }
                // Aviso/lembrete do pedido de barbeiro ainda pendente (inclusive com 0 tentativas, quando a
                // mensagem foi editada durante a espera ou o envio ficou adiado): sai mesmo sem a chave original.
                ?: dao.pendingOutboxForConversation(conversationId)
                    .lastOrNull {
                        stillWaitingForBarber && HumanWaiting.isNotice(it.deduplicationKey) && it.attempts < 3
                    }
                // Prompt pendente (resposta de mensagem editada na espera, lista reconstruída, pergunta do nome),
                // inclusive com 0 tentativas: é a mesma resposta, mesmo sem a chave original no lote.
                ?: dao.pendingOutboxForConversation(conversationId)
                    .lastOrNull {
                        activePromptSession &&
                            !it.deduplicationKey.startsWith(PersistentConversationCoordinator.CONFIRMATION_DEDUP_PREFIX) &&
                            !HumanWaiting.isNotice(it.deduplicationKey) &&
                            it.attempts < 3
                    }
            if (pendingPrompt != null && none { it.first.id == pendingPrompt.id }) {
                if (pendingPrompt.id !in batchOutboxIds) carriedRetryId = pendingPrompt.id
                add(pendingPrompt to false)
            }
        }
        return PendingRowsResult(pendingRows, carriedRetryId)
    }

    private suspend fun cancelUncombinableConfirmationsInTx(
        uncombinableConfirmationIds: List<String>,
        existingClient: String,
        collectors: ContinueTxCollectors,
    ) {
        if (uncombinableConfirmationIds.isEmpty()) return
        if (!snapshotCurrent()) throw StaleBatchException()
        val dao = db.dao()
        val cancelled = mutableListOf<String>()
        for (id in uncombinableConfirmationIds.distinct()) {
            if (dao.cancelOutboxById(id) == 1 &&
                settings?.isConfirmationWarningRecorded(id) != true
            ) {
                cancelled += id
            }
        }
        if (cancelled.isNotEmpty()) {
            collectors.unsentConfirmationIds += cancelled
            collectors.unsentConfirmationClientId = existingClient
        }
    }

    private suspend fun resolveEligibleInboundInTx(
        ctx: ContinueTxContext,
        initialBinding: ConversationBinding,
        classified: ClassifiedInbound,
        collectors: ContinueTxCollectors,
    ): TransactionOutcome {
        val prepared = prepareEligibleInboundInTx(ctx, initialBinding, classified, collectors)
        val ready = when (prepared) {
            is PrepareEligibleResult.Stop -> return prepared.outcome
            is PrepareEligibleResult.Ready -> prepared
        }
        val loopState = processEligibleInboundLoopInTx(
            ctx = ctx,
            activeBinding = ready.activeBinding,
            waitingPlan = ready.waitingPlan,
            returnInBatch = ready.returnInBatch,
            eligibleInbound = classified.eligibleInbound,
            collectors = collectors,
        )
        return finalizeEligibleInboundInTx(
            ctx = ctx,
            activeBinding = ready.activeBinding,
            classified = classified,
            waitingPlan = ready.waitingPlan,
            loopState = loopState,
            collectors = collectors,
        )
    }

    private suspend fun prepareEligibleInboundInTx(
        ctx: ContinueTxContext,
        initialBinding: ConversationBinding,
        classified: ClassifiedInbound,
        collectors: ContinueTxCollectors,
    ): PrepareEligibleResult {
        val dao = db.dao()
        val conversationId = ctx.batch.identityHash
        val currentTime = ctx.currentTime
        val initialSession = dao.conversation(conversationId)
        // Conversa esperando o barbeiro (HUMAN, sem pausa do dono): o robô só age para devolver ("0"), terminar de enviar
        // um aviso adiado ou lembrar (a cada 10 min, no máximo 3 por espera). Sem nada disso, segue calado como sempre.
        val waitingPlan = if (initialSession?.step == "HUMAN" && !initialSession.paused) {
            HumanWaiting.plan(dao.humanNoticeRows(conversationId), conversationId, currentTime)
        } else null
        val returnInBatch = classified.eligibleInbound.any { HumanWaiting.isReturnCommand(it.body) }
        val waitingNeedsAction = waitingPlan != null && (returnInBatch || waitingPlan.carry != null || waitingPlan.reminderDue)
        if (initialSession?.paused == true || (initialSession?.step == "HUMAN" && !waitingNeedsAction)) {
            if (!snapshotCurrent()) throw StaleBatchException()
            cancelAllPendingInTx(conversationId, collectors)
            for (event in classified.ignoredInbound) dao.insertEvent(InboundEventEntity(event.eventKey, currentTime))
            for (event in classified.eligibleInbound) dao.insertEvent(InboundEventEntity(event.eventKey, currentTime))
            dao.forgetOutboxSentAt(conversationId)
            val maxInboundTimestamp = maxOf(
                classified.eligibleInbound.maxOf { it.timestamp },
                classified.repeatedInbound.maxOfOrNull { it.timestamp } ?: 0L,
            )
            dao.saveMessagingBinding(
                initialBinding.copy(lastProcessedAt = maxOf(initialBinding.lastProcessedAt, maxInboundTimestamp)),
            )
            val silenceReason = if (isLoopBreakerHumanWait(initialBinding, initialSession)) {
                NOT_UNDERSTOOD_REASON
            } else {
                "Conversa com você; o robô volta 1 hora depois da sua última mensagem, ou quando você devolver"
            }
            return PrepareEligibleResult.Stop(TransactionOutcome.Silent(silenceReason))
        }
        // Check quota BEFORE creating a provisional client or committing any conversation/booking transition.
        val quota = settings?.checkOperationalQuota(conversationId, currentTime, initialBinding.automationSince)
            ?: OperationalQuotaResult.ALLOWED
        when (quota) {
            OperationalQuotaResult.ALLOWED -> Unit
            OperationalQuotaResult.CONVERSATION_MINUTE_LIMIT,
            OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT -> {
                if (!snapshotCurrent()) throw StaleBatchException()
                pauseForConversationQuota(initialBinding, currentTime)
                cancelAllPendingInTx(conversationId, collectors)
                for (event in ctx.events) dao.insertEvent(InboundEventEntity(event.eventKey, currentTime))
                dao.forgetOutboxSentAt(conversationId)
                return PrepareEligibleResult.Stop(
                    TransactionOutcome.ConversationQuotaPaused(
                        quota,
                        initialBinding.automationSince,
                    ),
                )
            }
            OperationalQuotaResult.GLOBAL_HOURLY_LIMIT -> {
                if (!snapshotCurrent()) throw StaleBatchException()
                for (event in ctx.events) dao.insertEvent(InboundEventEntity(event.eventKey, currentTime))
                dao.forgetOutboxSentAt(conversationId)
                return PrepareEligibleResult.Stop(TransactionOutcome.GlobalQuotaPaused)
            }
            OperationalQuotaResult.REJECTED ->
                return PrepareEligibleResult.Stop(
                    TransactionOutcome.Silent(
                        "Limite temporário de envio; o robô não respondeu",
                    ),
                )
        }
        // Figurinha depois do "ok" (ou do 1) não o desfaz; áudio antes dele, sim.
        val lastText = ctx.events.indexOf(classified.eligibleInbound.lastOrNull(::confirms) ?: classified.eligibleInbound.last())
        recordIgnoredInbound(
            conversationId,
            classified.ignoredInbound,
            currentTime,
            unanswered = classified.ignoredInbound.filter { ctx.events.indexOf(it) < lastText },
        )
        val activeBinding = if (initialBinding.clientId == null) {
            val provisionalId = UUID.randomUUID().toString()
            val cleanLabel = contactDisplayName(ctx.batch.displayLabel)
            val provisionalName = if (!isReadableDisplayName(cleanLabel)) {
                "Cliente WhatsApp"
            } else {
                safeTake(cleanLabel, 40).trim().takeIf(::isReadableDisplayName) ?: "Cliente WhatsApp"
            }
            dao.saveClient(
                ClientEntity(
                    id = provisionalId,
                    name = provisionalName,
                    phone = "",
                    source = "whatsapp",
                    nameConfirmed = false,
                ),
            )
            val newAutomationSince = maxOf(
                initialBinding.automationSince,
                (classified.eligibleInbound.first().timestamp - 1L).coerceAtLeast(0L),
            )
            initialBinding.copy(
                clientId = provisionalId,
                paused = false,
                automationSince = newAutomationSince,
            ).also { dao.saveMessagingBinding(it) }
        } else initialBinding
        return PrepareEligibleResult.Ready(activeBinding, waitingPlan, returnInBatch)
    }

    private suspend fun processEligibleInboundLoopInTx(
        ctx: ContinueTxContext,
        activeBinding: ConversationBinding,
        waitingPlan: HumanWaiting.Plan?,
        returnInBatch: Boolean,
        eligibleInbound: List<OperationalEvent>,
        collectors: ContinueTxCollectors,
    ): EligibleLoopState {
        val dao = db.dao()
        val conversationId = ctx.batch.identityHash
        val currentTime = ctx.currentTime
        val clientId = requireNotNull(activeBinding.clientId)
        val generation = activeBinding.automationSince
        val coordinator = PersistentConversationCoordinator(db, operational = true) { id ->
            if (!snapshotCurrent()) throw StaleBatchException()
            blocked(id, clientId, generation)
        }
        var lastReply: String? = null
        var streak = activeBinding.invalidStreak
        var nextPausedAt = activeBinding.pausedAt
        var robotGaveUpInBatch = false
        // Aviso/lembrete do pedido de barbeiro ou da 3ª não entendida deste lote (único): é a única linha que pode sair com a conversa em HUMAN.
        var humanNoticeId: String? = null
        var reminderPending = waitingPlan?.reminderDue == true && !returnInBatch
        for (event in eligibleInbound) {
            if (externallyBlocked(conversationId, clientId, generation)) throw StaleBatchException()
            val session = dao.conversation(conversationId)
            val waiting = session?.step == "HUMAN" && session.paused != true
            var leftWaiting = false
            if (waiting && HumanWaiting.isReturnCommand(event.body)) {
                // O próprio cliente devolveu ao robô. Caminho próprio, NÃO é o "devolver" do dono: não anda a geração
                // (a cota por conversa segue contando), não mexe na pausa geral nem desbloqueia. Sai do HUMAN, apaga o que
                // restou da sessão e deixa o coordenador responder com o menu normal.
                dao.cancelSupersededOutbox(conversationId)
                dao.deleteConversation(conversationId)
                db.menus().delete(conversationId)
                // Pediu (ou o robô desistiu) e voltou no mesmo lote: o dono não é avisado de nada. O aviso antigo, se houver, sai da bandeja.
                collectors.ownerNotices.removeAll { it is OwnerNotice.BarberRequested && it.conversationId == conversationId }
                collectors.ownerNotices += OwnerNotice.LeftWaiting(conversationId)
                if (streak >= LOOP_BREAKER_LIMIT) streak = LOOP_BREAKER_LIMIT - 1
                nextPausedAt = 0L
                robotGaveUpInBatch = false
                humanNoticeId = null
                lastReply = null
                leftWaiting = true
            } else if (session?.paused == true || session?.step == "HUMAN") {
                // Handoff or loop breaker is an intentional transition, not a stale external snapshot. Preserve it and consume history.
                dao.insertEvent(InboundEventEntity(event.eventKey, currentTime))
                // O aviso do pedido deste lote (ou um adiado) e as confirmações de horário não se cancelam aqui: o resto da fila
                // pendente sim. As confirmações que não são deste lote são canceladas mais abaixo, ao montar o envio.
                dao.cancelPendingOutboxExceptHumanNoticesAndConfirmations(conversationId)
                if (waiting && reminderPending) {
                    reminderPending = false
                    val id = "reply:${event.eventKey}"
                    val key = HumanWaiting.waitKey(conversationId, currentTime, event.eventKey)
                    if (dao.enqueue(OutboxEntity(id, conversationId, HumanWaiting.REMINDER, key)) != -1L) humanNoticeId = id
                }
                if (lastReply != humanNoticeId) lastReply = null
                continue
            }
            val result = coordinator.process(
                event.eventKey,
                conversationId,
                clientId,
                event.body,
                currentTime,
                preservePendingPrompt = true,
                handoffOnUnrecognized = streak + 1 >= LOOP_BREAKER_LIMIT,
                sentAt = event.timestamp,
            )
            if (!result.duplicate && result.reply != null) {
                if (result.robotGaveUp) {
                    streak = LOOP_BREAKER_LIMIT
                    nextPausedAt = currentTime
                    robotGaveUpInBatch = true
                } else if (result.unrecognizedInput) {
                    // Uma mensagem só sai para a cliente: a que passou na frente fica com a contagem da que ela substituiu.
                    streak = if (result.aheadOfQueue) maxOf(streak, 1) else streak + 1
                } else if (!result.humanRequested && !leftWaiting) {
                    // Pedir o barbeiro e mandar "0" não zeram o contador anti-laço: alternar os dois não o contorna.
                    streak = 0
                }
            }
            if (!result.duplicate) {
                lastReply = result.outboxId
                if (result.humanRequested || result.robotGaveUp) {
                    humanNoticeId = result.outboxId
                    collectors.ownerNotices += OwnerNotice.BarberRequested(
                        conversationId = conversationId,
                        at = currentTime,
                        robotDidNotUnderstand = result.robotGaveUp,
                    )
                }
                result.bookingChange?.let { collectors.ownerNotices += OwnerNotice.BookingChanged(it, currentTime) }
            }
        }
        return EligibleLoopState(
            lastReply = lastReply,
            streak = streak,
            nextPausedAt = nextPausedAt,
            robotGaveUpInBatch = robotGaveUpInBatch,
            humanNoticeId = humanNoticeId,
        )
    }

    private suspend fun finalizeEligibleInboundInTx(
        ctx: ContinueTxContext,
        activeBinding: ConversationBinding,
        classified: ClassifiedInbound,
        waitingPlan: HumanWaiting.Plan?,
        loopState: EligibleLoopState,
        collectors: ContinueTxCollectors,
    ): TransactionOutcome {
        val dao = db.dao()
        val conversationId = ctx.batch.identityHash
        val clientId = requireNotNull(activeBinding.clientId)
        val generation = activeBinding.automationSince
        // A newer notification can replace this snapshot while a confirmation is being persisted.
        // Roll back the entire batch, including provisional client, booking and inbound claims, instead of committing a partial transition.
        if (!enabledInTx() || !snapshotCurrent()) throw StaleBatchException()
        val currentBinding = ctx.bindings.get(conversationId) ?: throw StaleBatchException()
        if (currentBinding.blocked || currentBinding.clientId != clientId || currentBinding.automationSince != generation ||
            currentBinding.paused || ctx.bindings.clientLinkedElsewhere(conversationId, clientId))
            throw StaleBatchException()
        val maxInboundTimestamp = maxOf(
            classified.eligibleInbound.maxOf { it.timestamp },
            classified.repeatedInbound.maxOfOrNull { it.timestamp } ?: 0L,
        )
        val savedBinding = currentBinding.copy(
            lastProcessedAt = maxOf(currentBinding.lastProcessedAt, maxInboundTimestamp),
            invalidStreak = loopState.streak,
            pausedAt = loopState.nextPausedAt,
        )
        dao.saveMessagingBinding(savedBinding)
        val finalSession = dao.conversation(conversationId)
        val batchOutboxIds = ctx.events.asSequence()
            .filter {
                !it.own &&
                    !it.media &&
                    it.eventKey !in classified.suppressedByExpiredOwnKeys &&
                    it.timestamp > generation
            }
            .map { "reply:${it.eventKey}" }
            .toSet()
        if (savedBinding.paused || finalSession?.paused == true || finalSession?.step == "HUMAN") {
            // Esperando o barbeiro e sem pausa: sai UMA mensagem, o aviso/lembrete (do lote, ou o adiado que ainda estava
            // pendente), e com ele a confirmação de um horário já gravado neste lote, se houver.
            val stillWaiting = finalSession?.step == "HUMAN" && finalSession.paused != true && !savedBinding.paused
            val noticeId = if (stillWaiting) loopState.humanNoticeId ?: waitingPlan?.carry?.id else null
            val notice = noticeId?.let { dao.outboxMessage(it) }
                ?.takeIf { it.conversationId == conversationId && it.state == "PENDING" && it.attempts < 3 && HumanWaiting.isNotice(it.deduplicationKey) }
            if (notice != null) {
                return dispatchHumanNoticeInTx(
                    conversationId = conversationId,
                    savedBinding = savedBinding,
                    notice = notice,
                    batchOutboxIds = batchOutboxIds,
                    robotGaveUpInBatch = loopState.robotGaveUpInBatch,
                    collectors = collectors,
                )
            }
            cancelAllPendingInTx(conversationId, collectors)
            val reason = when {
                loopState.robotGaveUpInBatch || isLoopBreakerHumanWait(savedBinding, finalSession) ->
                    NOT_UNDERSTOOD_REASON
                finalSession?.step == "HUMAN" ->
                    "O cliente pediu para falar com você; o robô não responde até você devolver"
                else -> "Conversa com você; o robô volta 1 hora depois da sua última mensagem, ou quando você devolver"
            }
            return TransactionOutcome.Silent(reason)
        }
        val confirmationResult = eligiblePendingConfirmations(conversationId, batchOutboxIds)
        if (confirmationResult.cancelledUnwarnedIds.isNotEmpty()) {
            collectors.droppedConfirmationIds += confirmationResult.cancelledUnwarnedIds
            collectors.droppedConfirmationClientId = savedBinding.clientId ?: dao.conversation(conversationId)?.clientId ?: ""
        }
        val eligibleConfirmations = confirmationResult.eligible
        val lastReply = loopState.lastReply
        val dispatchItems = buildList {
            for (confirmation in eligibleConfirmations) {
                // A fresh inbound notification replaces any sleeping retry timer; make the still-valid confirmation ready now.
                if (confirmation.nextAttemptAt != 0L) {
                    dao.resetPendingOutboxBackoff(confirmation.id)
                }
                add(DispatchItem(confirmation.id, isConfirmation = true))
            }
            if (lastReply != null && none { it.outboxId == lastReply }) {
                val pending = dao.outboxMessage(lastReply)
                if (pending != null && pending.conversationId == conversationId && pending.state == "PENDING" && pending.attempts < 3) {
                    if (pending.nextAttemptAt != 0L) {
                        dao.resetPendingOutboxBackoff(pending.id)
                    }
                    add(DispatchItem(lastReply, isConfirmation = false, isNotice = HumanWaiting.isNotice(pending.deduplicationKey)))
                }
            }
        }
        return if (dispatchItems.isEmpty()) {
            // Replaying notification history is not authorization to resurrect an older unsent prompt.
            cancelAllPendingInTx(conversationId, collectors)
            TransactionOutcome.Nothing
        } else {
            val carriedId = lastReply?.takeIf { id -> id !in batchOutboxIds && dispatchItems.any { it.outboxId == id } }
            TransactionOutcome.Dispatch(savedBinding, dispatchItems, carriedOutboxId = carriedId, bookedSlots = snapshotBookedSlots(dispatchItems))
        }
    }

    private suspend fun dispatchHumanNoticeInTx(
        conversationId: String,
        savedBinding: ConversationBinding,
        notice: OutboxEntity,
        batchOutboxIds: Set<String>,
        robotGaveUpInBatch: Boolean,
        collectors: ContinueTxCollectors,
    ): TransactionOutcome.Dispatch {
        val dao = db.dao()
        // O horário já está na agenda: a confirmação vai junto do aviso, desde que o texto combinado caiba no limite.
        // Se passar do limite seguro, sai SÓ o aviso e a confirmação não combinável é cancelada com aviso à dona. Confirmação velha cai.
        val confirmationResult = eligiblePendingConfirmations(conversationId, batchOutboxIds)
        val confirmations = confirmationResult.eligible
        val cancelledDroppedIds = confirmationResult.cancelledUnwarnedIds.toMutableList()
        dao.cancelPendingOutboxExceptHumanNoticesAndConfirmations(conversationId)
        for (row in dao.pendingConfirmations(conversationId)) {
            if (confirmations.none { it.id == row.id } &&
                dao.cancelOutboxById(row.id) == 1 &&
                settings?.isConfirmationWarningRecorded(row.id) != true
            ) {
                cancelledDroppedIds += row.id
            }
        }
        if (cancelledDroppedIds.isNotEmpty()) {
            collectors.droppedConfirmationIds += cancelledDroppedIds
            collectors.droppedConfirmationClientId = savedBinding.clientId ?: dao.conversation(conversationId)?.clientId ?: ""
        }
        val combinedConfirmations = if (
            confirmations.isNotEmpty() &&
            OutboxDispatcher.combinedFitsLimit(confirmations.map { it.body }, notice.body)
        ) {
            confirmations
        } else {
            emptyList()
        }
        if (confirmations.isNotEmpty() && combinedConfirmations.isEmpty()) {
            val cancelledUncombinable = mutableListOf<String>()
            for (confirmation in confirmations) {
                if (dao.cancelOutboxById(confirmation.id) == 1 &&
                    settings?.isConfirmationWarningRecorded(confirmation.id) != true
                ) {
                    cancelledUncombinable += confirmation.id
                }
            }
            if (cancelledUncombinable.isNotEmpty()) {
                collectors.unsentConfirmationIds += cancelledUncombinable
                collectors.unsentConfirmationClientId = savedBinding.clientId ?: dao.conversation(conversationId)?.clientId ?: ""
            }
        }
        for (confirmation in combinedConfirmations) {
            if (confirmation.nextAttemptAt != 0L) dao.resetPendingOutboxBackoff(confirmation.id)
        }
        if (notice.nextAttemptAt != 0L) dao.resetPendingOutboxBackoff(notice.id)
        val noticeItems = listOf(
            DispatchItem(
                notice.id,
                isConfirmation = combinedConfirmations.isNotEmpty(),
                isNotice = true,
                confirmationIds = combinedConfirmations.map { it.id },
            ),
        )
        return TransactionOutcome.Dispatch(
            savedBinding,
            noticeItems,
            carriedOutboxId = notice.id.takeIf { it !in batchOutboxIds },
            bookedSlots = snapshotBookedSlots(noticeItems),
            diagnosticReason = if (robotGaveUpInBatch) {
                NOT_UNDERSTOOD_REASON
            } else {
                null
            },
        )
    }

    private class ContinueTxContext(
        val batch: OperationalBatch,
        val currentTime: Long,
        val blindUntil: Long,
        val oldestAnsweredClient: Long?,
        val events: List<OperationalEvent>,
        val carriedOwn: List<OperationalEvent>,
        val carriedOwnPrecedence: Map<String, Set<String>>,
        val eventsAndCarried: List<OperationalEvent>,
        val expiredOutboxIds: Set<String>,
        val wasEnabled: Boolean,
        val bindings: ConversationBindings,
        val outboxOwnCutoff: Long,
    )

    private class ContinueTxCollectors(
        val observedLeftWaiting: MutableList<String>,
        val ownerNotices: MutableList<OwnerNotice> = mutableListOf(),
        var expiredConfirmationClientId: String? = null,
        val expiredConfirmationIds: MutableList<String> = mutableListOf(),
        var droppedConfirmationClientId: String? = null,
        val droppedConfirmationIds: MutableList<String> = mutableListOf(),
        val unsentConfirmationIds: MutableList<String> = mutableListOf(),
        var unsentConfirmationClientId: String? = null,
    ) {
        fun clear() {
            ownerNotices.clear()
            observedLeftWaiting.clear()
            expiredConfirmationClientId = null
            expiredConfirmationIds.clear()
            droppedConfirmationClientId = null
            droppedConfirmationIds.clear()
            unsentConfirmationIds.clear()
            unsentConfirmationClientId = null
        }

        fun toResult(outcome: TransactionOutcome): ContinueTxResult = ContinueTxResult(
            outcome = outcome,
            expiredConfirmationClientId = expiredConfirmationClientId
                ?.takeIf { it.isNotBlank() },
            expiredConfirmationIds = expiredConfirmationIds.distinct(),
            droppedConfirmationClientId = droppedConfirmationClientId
                ?.takeIf { it.isNotBlank() },
            droppedConfirmationIds = droppedConfirmationIds.distinct(),
            unsentConfirmationClientId = unsentConfirmationClientId
                ?.takeIf { it.isNotBlank() },
            unsentConfirmationIds = unsentConfirmationIds.distinct(),
            ownerNotices = (
                observedLeftWaiting.map {
                    OwnerNotice.LeftWaiting(it, resetThrottle = true)
                } + ownerNotices
                ).distinct(),
        )
    }

    private data class AutoResumeResult(
        val afterResumeBinding: ConversationBinding?,
        val suppressedExpiredOwnExpiry: Long?,
    )

    private sealed interface OwnAndSuppressedResult {
        data class Stop(val outcome: TransactionOutcome) : OwnAndSuppressedResult
        data class Continue(
            val binding: ConversationBinding,
            val newOwnEcho: Boolean,
            val suppressedByExpiredOwnEvents: List<OperationalEvent>,
            val suppressedByExpiredOwnKeys: Set<String>,
        ) : OwnAndSuppressedResult
    }

    private class ClassifiedInbound(
        val inboundInWindow: List<OperationalEvent>,
        val ignoredInbound: List<OperationalEvent>,
        val repeatedInbound: List<OperationalEvent>,
        val eligibleInbound: List<OperationalEvent>,
        val suppressedByExpiredOwnKeys: Set<String>,
    )

    private data class WatermarkFallbackResult(
        val proceed: Boolean,
        val confirmationsOnly: Boolean,
    )

    private data class PendingRowsResult(
        val pendingRows: List<Pair<OutboxEntity, Boolean>>,
        val carriedRetryId: String?,
    )

    private sealed interface PrepareEligibleResult {
        data class Stop(val outcome: TransactionOutcome) : PrepareEligibleResult
        data class Ready(
            val activeBinding: ConversationBinding,
            val waitingPlan: HumanWaiting.Plan?,
            val returnInBatch: Boolean,
        ) : PrepareEligibleResult
    }

    private class EligibleLoopState(
        val lastReply: String?,
        val streak: Int,
        val nextPausedAt: Long,
        val robotGaveUpInBatch: Boolean,
        val humanNoticeId: String?,
    )

    // Pergunta/menu da conversa (`reply:<evento>`) não traz metadado que a separe de textos
    // ligados ao horário cancelado ("Essa ação já foi concluída", lista de horários, limite de 2);
    // cancelar evita informação falsa e impede que a linha fique presa em PENDING.
    private suspend fun cancelFollowingPrompts(state: DispatchState, fromIndex: Int) {
        val promptIndices = ((fromIndex + 1) until state.items.size).filter { j ->
            val next = state.items[j]
            !next.isConfirmation && !next.isNotice
        }
        if (promptIndices.isEmpty()) return
        cancelPromptOutboxIds(promptIndices.map { state.items[it].outboxId })
        state.cancelledPromptIndices += promptIndices
    }

    private suspend fun hasPendingConfirmationFrom(items: List<DispatchItem>, fromIndex: Int): Boolean {
        val dao = db.dao()
        return items.drop(fromIndex)
            .filter { it.isConfirmation }
            .flatMap { it.confirmationIds.ifEmpty { listOf(it.outboxId) } }
            .any { id -> dao.outboxMessage(id)?.let { it.state == "PENDING" && it.attempts < 3 } == true }
    }

    private suspend fun runDispatchLoop(
        state: DispatchState,
        conversationId: String,
        startIndex: Int,
        checkingPostPacing: Boolean,
    ): DispatchStep {
        val pauseGate: suspend (String, Boolean) -> Boolean = { id, notice ->
            dispatchBlockedInTransaction(id, state.expectedClient, state.generation, notice)
        }
        val deferGate: suspend (String) -> Boolean = {
            DataMaintenanceLock.isMaintenanceActive || !enabledInTx() || !snapshotCurrent()
        }
        for (index in startIndex until state.items.size) {
            if (index in state.cancelledPromptIndices) continue
            val item = state.items[index]
            val isSecondaryAfterSent = state.anySent && index > 0 && !item.isConfirmation
            val postPacingNow = checkingPostPacing && index == startIndex
            val hasConfirmationAhead = hasPendingConfirmationFrom(state.items, index)
            if (!postPacingNow) {
                when (val gate = evaluateDispatchGateLocked(item.outboxId, state.expectedClient, state.generation, hasConfirmationAhead, item.confirmationIds)) {
                    DispatchGate.Ready -> Unit
                    is DispatchGate.Cancel -> {
                        cancelRemainingItems(state.items, index, state.expectedClient)
                        if (!state.anySent) recordSilence(gate.reason)
                        return DispatchStep.Finished(state.finalResult)
                    }
                    is DispatchGate.Defer -> {
                        if (isSecondaryAfterSent) {
                            db.dao().cancelOutboxById(item.outboxId)
                            break
                        }
                        if (confirmationDroppedByBookingChange(item, state.bookedSlots)) {
                            cancelFollowingPrompts(state, index)
                            continue
                        }
                        if (gate.needsDismissedCheck) {
                            return DispatchStep.NeedsDismissedCheck(
                                state = state,
                                index = index,
                                item = item,
                                insideCancellationGuard = true,
                                warnCancelledAfter = true,
                                returnResult = null,
                                useReturnResult = false,
                                retryAt = gate.retryAt,
                            )
                        }
                        warnConfirmationsCancelledElsewhere(state.items, index, state.expectedClient, state.bookedSlots)
                        if (gate.retryAt != null) {
                            pendingBackoffRetryAt = gate.retryAt
                        }
                        return DispatchStep.Finished(state.finalResult)
                    }
                }
            }
            try {
                if (postPacingNow) {
                    when (val gate = evaluateDispatchGateLocked(item.outboxId, state.expectedClient, state.generation, hasConfirmationAhead, item.confirmationIds)) {
                        DispatchGate.Ready -> Unit
                        is DispatchGate.Cancel -> {
                            cancelRemainingItems(state.items, index, state.expectedClient)
                            if (!state.anySent) recordSilence(gate.reason)
                            return DispatchStep.Finished(state.finalResult)
                        }
                        is DispatchGate.Defer -> {
                            if (confirmationDroppedByBookingChange(item, state.bookedSlots)) {
                                cancelFollowingPrompts(state, index)
                                continue
                            }
                            if (gate.needsDismissedCheck) {
                                return DispatchStep.NeedsDismissedCheck(
                                    state = state,
                                    index = index,
                                    item = item,
                                    insideCancellationGuard = true,
                                    warnCancelledAfter = true,
                                    returnResult = null,
                                    useReturnResult = false,
                                    retryAt = gate.retryAt,
                                )
                            }
                            warnConfirmationsCancelledElsewhere(state.items, index, state.expectedClient, state.bookedSlots)
                            if (gate.retryAt != null) {
                                pendingBackoffRetryAt = gate.retryAt
                            }
                            return DispatchStep.Finished(state.finalResult)
                        }
                    }
                } else if (replyPacing !== ReplyPacing.None && !state.paced) {
                    state.paced = true
                    return DispatchStep.NeedsPacing(state, index, item)
                }
                val result = OutboxDispatcher(
                    db = db,
                    adapter = adapter,
                    pauseGate = { id -> pauseGate(id, item.isNotice) },
                    retryUnavailable = !isSecondaryAfterSent,
                    now = now,
                    cancelOnUnavailable = isSecondaryAfterSent,
                    deferGate = deferGate,
                    beforeClaim = {
                        settings?.releaseExpiredHourlyLimitPauseIfNeeded()
                        enabled()
                    },
                ).dispatch(item.outboxId, item.confirmationIds)
                if (result == SendResult.Sent) {
                    state.anySent = true
                    state.finalResult = SendResult.Sent
                } else if (result != null) {
                    if (isSecondaryAfterSent) {
                        // Primary confirmation already succeeded; do not fail or retry a secondary message if the notification closed.
                        break
                    }
                    val currentState = db.dao().outboxMessage(item.outboxId)?.state
                    if (item.isConfirmation &&
                        currentState == "CANCELLED" &&
                        !MessagingSettings.isQuotaUnavailable(result) &&
                        result is SendResult.Unavailable &&
                        confirmationDroppedByBookingChange(item, state.bookedSlots)
                    ) {
                        cancelFollowingPrompts(state, index)
                        state.cancelledConfirmationResult = result
                        continue
                    }
                    if (result is SendResult.Unavailable &&
                        !DataMaintenanceLock.isMaintenanceActive &&
                        dispatchBlocked(conversationId, state.expectedClient, state.generation, item.isNotice)
                    ) {
                        // Pausa do robô ou assunção da conversa durante o envio: o despachante pode ter devolvido
                        // a linha a PENDING para uma nova tentativa que não vai acontecer; cancela o que sobrou e avisa.
                        cancelRemainingItems(state.items, index, state.expectedClient)
                        warnConfirmationsCancelledElsewhere(state.items, index, state.expectedClient, state.bookedSlots)
                        if (currentState == "FAILED" && item.isConfirmation) {
                            val failedIds = item.confirmationIds.ifEmpty { listOf(item.outboxId) }
                                .filter { db.dao().outboxMessage(it)?.state == "FAILED" && settings?.isConfirmationWarningRecorded(it) != true }
                            if (failedIds.isNotEmpty()) {
                                recordUnsentConfirmationWarning(state.expectedClient, failedIds)
                            }
                        }
                        return DispatchStep.Finished(result)
                    }
                    if (item.isConfirmation) {
                        if (currentState == "FAILED" || currentState == "UNCERTAIN") {
                            // O lote para aqui: a confirmação seguinte que ficasse PENDING não sairia nunca nem avisaria.
                            val unsent = db.withTransaction {
                                val collected = mutableListOf<String>()
                                for (j in (index + 1) until state.items.size) {
                                    collected += cancelItem(state.items[j])
                                }
                                // Só FAILED avisa "não foi enviada": em UNCERTAIN o envio pode ter saído e outbox.uncertain
                                // já exibe o alerta dedicado de conferência nas telas Funcionamento e Saúde do sistema.
                                if (currentState == "FAILED") {
                                    val dao = db.dao()
                                    collected += item.confirmationIds.ifEmpty { listOf(item.outboxId) }
                                        .filter { dao.outboxMessage(it)?.state == "FAILED" }
                                }
                                collected
                            }
                            val unwarned = unsent.filter { settings?.isConfirmationWarningRecorded(it) != true }
                            if (unwarned.isNotEmpty()) {
                                recordUnsentConfirmationWarning(state.expectedClient, unwarned)
                            }
                        } else if (
                            currentState == "PENDING" &&
                            !DataMaintenanceLock.isMaintenanceActive &&
                            enabled() &&
                            !snapshotCurrent() &&
                            (item.confirmationIds.isEmpty() ||
                                item.confirmationIds.any { db.dao().outboxMessage(it)?.state == "PENDING" })
                        ) {
                            return DispatchStep.NeedsDismissedCheck(
                                state = state,
                                index = index,
                                item = item,
                                insideCancellationGuard = true,
                                warnCancelledAfter = false,
                                returnResult = result,
                                useReturnResult = true,
                            )
                        } else if (currentState == "CANCELLED") {
                            // O despachante cancelou a linha ao reivindicar o envio (a cota do minuto da conversa ou a da hora
                            // estourou DENTRO do despacho, depois de o portão ver "pronto"): a confirmação do horário gravado morre,
                            // e as seguintes do lote também não saem.
                            cancelItemsInTransaction(state.items, index + 1)
                            warnConfirmationsCancelledElsewhere(state.items, index, state.expectedClient, state.bookedSlots)
                        }
                    }
                    return DispatchStep.Finished(result)
                } else if (isSecondaryAfterSent) {
                    db.dao().cancelOutboxById(item.outboxId)
                    break
                } else {
                    if (confirmationDroppedByBookingChange(item, state.bookedSlots)) {
                        cancelFollowingPrompts(state, index)
                        continue
                    }
                    if (!DataMaintenanceLock.isMaintenanceActive &&
                        dispatchBlocked(conversationId, state.expectedClient, state.generation, item.isNotice)
                    ) {
                        // Pausa ou mudança de vínculo entre o portão e a reivindicação: OutboxDispatcher não cancela antes do claim.
                        cancelRemainingItems(state.items, index, state.expectedClient)
                        warnConfirmationsCancelledElsewhere(state.items, index, state.expectedClient, state.bookedSlots)
                        return DispatchStep.Finished(state.finalResult)
                    }
                    val currentRow = if (!DataMaintenanceLock.isMaintenanceActive) {
                        db.dao().outboxMessage(item.outboxId)
                    } else {
                        null
                    }
                    if (currentRow?.state == "PENDING" && enabled()) {
                        if (!snapshotCurrent()) {
                            if (hasConfirmationAhead) {
                                return DispatchStep.NeedsDismissedCheck(
                                    state = state,
                                    index = index,
                                    item = item,
                                    insideCancellationGuard = true,
                                    warnCancelledAfter = true,
                                    returnResult = null,
                                    useReturnResult = false,
                                )
                            }
                        } else {
                            val backoffNow = now()
                            val dao = db.dao()
                            val maxRetryAt = (listOf(item.outboxId) + item.confirmationIds).distinct()
                                .mapNotNull { id ->
                                    dao.outboxMessage(id)?.takeIf {
                                        it.state == "PENDING" && it.attempts < 3 && it.nextAttemptAt > backoffNow
                                    }?.nextAttemptAt
                                }.maxOrNull()
                            if (maxRetryAt != null) {
                                pendingBackoffRetryAt = maxRetryAt
                            }
                        }
                    }
                    warnConfirmationsCancelledElsewhere(state.items, index, state.expectedClient, state.bookedSlots)
                    return DispatchStep.Finished(state.finalResult)
                }
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    withProcessingSameEpoch(state.capturedEpoch) {
                        handleDispatchCancellation(state, index, item, conversationId)
                    }
                }
                throw cancelled
            }
        }
        return DispatchStep.Finished(state.finalResult ?: state.cancelledConfirmationResult)
    }

    private suspend fun handleDispatchCancellation(
        state: DispatchState,
        index: Int,
        item: DispatchItem,
        conversationId: String,
    ) {
        if (!item.isConfirmation) return
        val currentState = db.dao().outboxMessage(item.outboxId)?.state
        when (currentState) {
            "FAILED", "UNCERTAIN" -> {
                val unsent = db.withTransaction {
                    val dao = db.dao()
                    val collected = mutableListOf<String>()
                    for (j in (index + 1) until state.items.size) {
                        collected += cancelItem(state.items[j])
                    }
                    val alreadyInUnsent = collected.toSet()
                    for (j in (index + 1) until state.items.size) {
                        val next = state.items[j]
                        if (!next.isConfirmation) continue
                        for (id in next.confirmationIds.ifEmpty { listOf(next.outboxId) }) {
                            if (id in alreadyInUnsent) continue
                            val row = dao.outboxMessage(id)
                            if (row != null && row.state == "CANCELLED" &&
                                bookedSlotStillOnAgenda(row.deduplicationKey, state.bookedSlots[id])
                            ) {
                                collected += id
                            }
                        }
                    }
                    if (currentState == "FAILED") {
                        collected += item.confirmationIds.ifEmpty { listOf(item.outboxId) }
                            .filter { id ->
                                val r = dao.outboxMessage(id)
                                r != null && r.state == "FAILED" &&
                                    bookedSlotStillOnAgenda(r.deduplicationKey, state.bookedSlots[id])
                            }
                    }
                    collected
                }
                val unwarned = unsent.distinct().filter { settings?.isConfirmationWarningRecorded(it) != true }
                if (unwarned.isNotEmpty()) {
                    recordUnsentConfirmationWarning(state.expectedClient, unwarned)
                }
            }
            "CANCELLED" -> {
                if (confirmationDroppedByBookingChange(item, state.bookedSlots)) {
                    cancelFollowingPrompts(state, index)
                } else {
                    cancelItemsInTransaction(state.items, index + 1)
                }
                warnConfirmationsCancelledElsewhere(state.items, index, state.expectedClient, state.bookedSlots)
            }
            "PENDING" -> {
                if (!DataMaintenanceLock.isMaintenanceActive &&
                    dispatchBlocked(conversationId, state.expectedClient, state.generation, item.isNotice)
                ) {
                    cancelRemainingItems(state.items, index, state.expectedClient)
                }
                warnConfirmationsCancelledElsewhere(state.items, index, state.expectedClient, state.bookedSlots)
            }
        }
    }

    /**
     * O robô segue ligado e sem pausa da dona, mas o ouvinte de notificações está desconectado (queda/religação do Android).
     * Diferente de pausa, desligamento ou licença vencida, que são definitivos para o que chegou: aqui a mensagem volta
     * na releitura da bandeja quando o ouvinte reconecta.
     */
    private suspend fun enabledInTx(): Boolean = enabledInTransaction?.invoke() ?: enabled()

    private fun listenerDroppedWhileOn(): Boolean =
        settings != null && settings.operationalEnabled && !settings.paused && !settings.listenerConnected

    private fun listenerDroppedWhileOnInTransaction(): Boolean =
        settings != null && settings.operationalEnabled && !settings.isPausedAsStored() && !settings.listenerConnected

    /**
     * A hora da pausa conta da ÚLTIMA fala da dona, não de quando o robô a viu (fila, ouvinte caído): "o robô volta nela
     * 1 hora depois da sua última mensagem". Nunca no futuro, nunca antes de uma pausa que já conta mais tarde, e nunca 0
     * (0 é "pausa sem prazo").
     */
    private fun ownPauseAt(ownSpeechAt: Long, currentTime: Long, previousPausedAt: Long = 0L): Long {
        val effectivePrevious = if (previousPausedAt - currentTime > FUTURE_GENERATION_TOLERANCE_MS) 0L else previousPausedAt
        return maxOf(effectivePrevious, ownSpeechAt).coerceIn(1L, maxOf(1L, currentTime))
    }

    private fun ownerPausedBinding(
        conversationId: String,
        displayLabel: String,
        ownSpeechAt: Long,
        currentTime: Long,
    ): ConversationBinding = ConversationBinding(
        conversationId = conversationId,
        displayLabel = safeTake(displayLabel, 120),
        clientId = null,
        paused = true,
        lastSeenAt = currentTime,
        automationSince = 0,
        lastProcessedAt = 0,
        blocked = false,
        invalidStreak = 0,
        pausedAt = ownPauseAt(ownSpeechAt, currentTime),
    )

    // Corte da última restauração/limpeza (outbox vazio): evita confundir eco velho do robô com fala do dono em conversa nova.
    private fun activeOwnSpeechCutoff(currentTime: Long): Long {
        val fromSettings = try {
            settings?.activeOwnSpeechCutoff(currentTime)
        } catch (_: RuntimeException) {
            null
        }
        if (fromSettings != null) return fromSettings
        val context = AppDatabase.appContextFor(db) ?: return 0L
        return try {
            RobotWatchState(context).activeOwnSpeechCutoff(currentTime)
        } catch (_: RuntimeException) {
            0L
        }
    }

    /**
     * Lote que a bandeja já não confirma (notificação dispensada ou trocada antes do robô chegar): ele não pode responder,
     * mas a fala do dono nele aconteceu. Sem gravá-la, uma queda do serviço (a memória da fila é só RAM) faria o robô
     * responder por cima do dono na próxima mensagem. Conversa bloqueada fica intocada; sem vínculo ainda, cria na mesma
     * transação o vínculo pausado igual ao caminho normal (reconhecível depois por `ConversationBindings.observe`, fora da
     * cota de 100 desconhecidos); já existente sem pausa, pausa; já pausada, a fala nova renova a hora, e a pausa sem prazo
     * (inclusive a por limite com pedido de barbeiro sem resposta) ganha a hora contada dessa fala, como no caminho normal
     * (só o cliente ligado a outra conversa fica sem prazo).
     * Vale com o robô desligado e em pausa global, como no caminho normal, e também com o ouvinte caído, onde o caminho
     * normal NÃO grava (devolve o lote à releitura): com o ouvinte caído não se
     * sabe se a notificação foi dispensada ou só ficou ilegível, mas gravar é seguro nos dois casos. Dispensada, a fala não
     * volta na releitura e sem isto se perderia; ilegível, a releitura traz a mesma fala já gravada, que não pausa de novo, e a
     * conversa já está pausada como o caminho normal a deixaria. Nunca responde. Repetir é seguro: o evento gravado não pausa
     * duas vezes.
     */
    private suspend fun pauseForOwnerSpeechOfStaleBatch(
        conversationId: String,
        displayLabel: String,
        ownEvents: List<OperationalEvent>,
        currentTime: Long,
    ) {
        // Robô desligado ou em pausa global não impede gravar a pausa da conversa (o caminho normal grava). Com o ouvinte
        // caído o caminho normal NÃO grava, mas aqui sim: esperar a releitura da bandeja perderia a fala de uma notificação
        // já dispensada.
        if (ownEvents.isEmpty() || !isAndroidSupportedForRobot(sdkInt)) return
        val outboxOwnCutoff = activeOwnSpeechCutoff(currentTime)
        val unsentConfirmationIds = mutableListOf<String>()
        var unsentConfirmationClientId: String? = null
        var leftWaiting = false
        db.runCommittedTransaction(
            needsPostCommit = { it.unsentConfirmationIds.isNotEmpty() || it.leftWaiting },
            postCommit = { outcome ->
                var firstError: Throwable? = null
                if (outcome.unsentConfirmationIds.isNotEmpty()) {
                    try {
                        recordUnsentConfirmationWarning(
                            outcome.clientId,
                            outcome.unsentConfirmationIds,
                        )
                    } catch (vm: VirtualMachineError) {
                        throw vm
                    } catch (error: Throwable) {
                        firstError = mergePostCommitError(firstError, error)
                    }
                }
                if (outcome.leftWaiting) {
                    try {
                        deliverOwnerNotices(
                            listOf(OwnerNotice.LeftWaiting(conversationId, resetThrottle = true)),
                        )
                    } catch (vm: VirtualMachineError) {
                        throw vm
                    } catch (error: Throwable) {
                        firstError = mergePostCommitError(firstError, error)
                    }
                }
                val error = firstError
                if (error != null) throw error
            },
        ) {
            leftWaiting = false
            unsentConfirmationIds.clear()
            unsentConfirmationClientId = null
            val dao = db.dao()
            val binding = dao.messagingBinding(conversationId)
            if (binding != null && binding.blocked) {
                return@runCommittedTransaction StaleOwnerSpeechOutcome()
            }
            // Já pausada: a fala nova renova a hora e dá prazo à pausa sem prazo, igual ao caminho normal (sem isso a conversa
            // ficava presa até alguém devolvê-la); só o cliente ligado a outra conversa segue sem prazo, por segurança.
            if (binding != null && binding.paused &&
                binding.clientId?.let { ConversationBindings(db).clientLinkedElsewhere(conversationId, it) } == true
            ) {
                return@runCommittedTransaction StaleOwnerSpeechOutcome()
            }
            val effectiveAutomationSince = maxOf(
                binding?.let { effectiveOwnClockMark(it.automationSince, currentTime) } ?: 0L,
                outboxOwnCutoff,
            )
            val effectivePausedAt = binding?.let { effectiveOwnClockMark(it.pausedAt, currentTime) } ?: 0L
            val alreadyPaused = binding?.paused == true
            var ownerSpoke = false
            var ownerSpokeAt = 0L
            for (event in ownEvents) {
                if (event.timestamp <= effectiveAutomationSince) continue
                if (dao.insertEvent(InboundEventEntity(event.eventKey, currentTime)) != -1L &&
                    (!alreadyPaused || event.timestamp > effectivePausedAt) &&
                    isHumanOwnSpeech(conversationId, event)
                ) {
                    ownerSpoke = true
                    ownerSpokeAt = maxOf(ownerSpokeAt, event.timestamp)
                }
            }
            if (ownerSpoke) {
                dao.forgetOutboxSentAt(conversationId)
                // `pause()` cancela toda a fila PENDING da conversa: recolhe antes as confirmações de horário
                // ainda não avisadas para o dono saber, uma vez só, que a confirmação não foi enviada.
                val unwarned = dao.pendingConfirmations(conversationId)
                    .filter { settings?.isConfirmationWarningRecorded(it.id) != true }
                if (unwarned.isNotEmpty()) {
                    unsentConfirmationIds += unwarned.map { it.id }
                    unsentConfirmationClientId = binding?.clientId ?: dao.conversation(conversationId)?.clientId
                }
                if (binding == null) {
                    dao.saveMessagingBinding(ownerPausedBinding(conversationId, displayLabel, ownerSpokeAt, currentTime))
                    dao.cancelPendingOutbox(conversationId)
                } else {
                    ConversationBindings(db, onLeftWaiting = { leftWaiting = true })
                        .pause(conversationId, now = ownPauseAt(ownerSpokeAt, currentTime, binding.pausedAt))
                }
            }
            StaleOwnerSpeechOutcome(
                clientId = unsentConfirmationClientId?.takeIf { it.isNotBlank() },
                unsentConfirmationIds = unsentConfirmationIds.distinct(),
                leftWaiting = leftWaiting,
            )
        }
    }

    /** Mesma proteção para o serviço, que descarta o lote antes de chamar [process] quando a bandeja não o confirma. */
    internal suspend fun recordOwnerSpeechOfStaleBatch(
        batch: OperationalBatch,
        carriedOwnEvents: List<OperationalEvent> = emptyList(),
    ) {
        DataMaintenanceLock.withProcessingIfIdle {
            val currentTime = now()
            if (currentTime < 0 || !batch.identityHash.matches(IDENTITY_HASH_REGEX)) return@withProcessingIfIdle Unit
            val own = (batch.events + carriedOwnEvents).asSequence()
                .filter {
                    it.own && it.eventKey.isNotBlank() && it.body.isNotBlank() && it.body.length <= 4096 &&
                        it.timestamp > 0 && it.timestamp <= currentTime &&
                        OperationalEventAge.observableOwn(it.timestamp, currentTime)
                }
                .distinctBy { it.eventKey }
                .sortedBy { it.timestamp }
                .toList()
                // Teto de 25: ficam as MAIS RECENTES (a última fala da dona é a que conta; ver a mesma regra em [process]).
                .takeLast(25)
            pauseForOwnerSpeechOfStaleBatch(batch.identityHash, batch.displayLabel, own, currentTime)
            forgetSentBeforeUnanswered(batch.identityHash, batch.events)
        }
    }

    /**
     * Encerra confirmações PENDING deste lote quando a bandeja continuou ilegível até o limite de tentativas
     * (ou sem autorização) e a resposta não vai mais sair, gravando o aviso ao dono para cada uma ainda não avisada.
     */
    internal suspend fun cancelPendingConfirmationsOfStaleBatch(
        batch: OperationalBatch,
        allInConversation: Boolean = false,
    ) {
        DataMaintenanceLock.withProcessingIfIdle<Unit> {
            if (!batch.identityHash.matches(IDENTITY_HASH_REGEX)) return@withProcessingIfIdle
            val batchOutboxIds = batch.events.asSequence()
                .filter { !it.own && !it.media }
                .map { "reply:${it.eventKey}" }
                .toSet()
            if (!allInConversation && batchOutboxIds.isEmpty()) return@withProcessingIfIdle
            db.runCommittedTransaction<StaleCancelledConfirmations>(
                needsPostCommit = { it.cancelledIds.isNotEmpty() },
                postCommit = { outcome ->
                    val unwarned = outcome.cancelledIds.filter {
                        settings?.isConfirmationWarningRecorded(it) != true
                    }
                    if (unwarned.isNotEmpty()) {
                        recordUnsentConfirmationWarning(outcome.clientId, unwarned)
                    }
                },
            ) {
                val cancelled = mutableListOf<String>()
                var clientId: String? = null
                val dao = db.dao()
                val binding = dao.messagingBinding(batch.identityHash)
                if (binding?.blocked == true) {
                    return@runCommittedTransaction StaleCancelledConfirmations()
                }
                for (row in dao.pendingConfirmations(batch.identityHash)) {
                    if ((allInConversation || row.id in batchOutboxIds) &&
                        dao.cancelOutboxById(row.id) == 1
                    ) {
                        cancelled += row.id
                    }
                }
                if (cancelled.isNotEmpty()) {
                    clientId = binding?.clientId ?: dao.conversation(batch.identityHash)?.clientId
                }
                StaleCancelledConfirmations(
                    clientId = clientId?.takeIf { it.isNotBlank() },
                    cancelledIds = cancelled.distinct(),
                )
            }
            Unit
        }
    }

    /** Cancela o item e as confirmações que iriam junto; devolve as confirmações de horário que de fato estavam PENDING. */
    private suspend fun cancelItem(item: DispatchItem): List<String> {
        val dao = db.dao()
        val cancelledConfirmations = mutableListOf<String>()
        if (dao.cancelOutboxById(item.outboxId) == 1 && item.isConfirmation && item.confirmationIds.isEmpty()) {
            cancelledConfirmations += item.outboxId
        }
        for (id in item.confirmationIds) {
            if (dao.cancelOutboxById(id) == 1) cancelledConfirmations += id
        }
        return cancelledConfirmations
    }

    /** Cancela em transação única uma faixa de itens; devolve os IDs de confirmação que de fato estavam PENDING. */
    private suspend fun cancelItemsInTransaction(items: List<DispatchItem>, fromIndex: Int): List<String> =
        if (fromIndex >= items.size) {
            emptyList()
        } else {
            db.withTransaction {
                val unsent = mutableListOf<String>()
                for (j in fromIndex until items.size) unsent += cancelItem(items[j])
                unsent
            }
        }

    /** Cancela em transação única os prompts seguintes ainda pendentes. */
    internal suspend fun cancelPromptOutboxIds(outboxIds: List<String>) {
        if (outboxIds.isEmpty()) return
        db.withTransaction {
            val dao = db.dao()
            for (id in outboxIds) {
                dao.cancelOutboxById(id)
            }
        }
    }

    /**
     * O portão de envio recusou (pausa da dona, robô desligado, vínculo mudado) depois de a transação já ter gravado o horário na
     * agenda: o que ainda estava PENDING não sai mais, e a dona é avisada, uma vez por confirmação, de que o cliente não a recebeu.
     */
    private suspend fun cancelRemainingItems(items: List<DispatchItem>, fromIndex: Int, clientId: String) {
        withContext(NonCancellable) {
            val unsent = cancelItemsInTransaction(items, fromIndex)
            val unwarned = unsent.filter { settings?.isConfirmationWarningRecorded(it) != true }
            if (unwarned.isNotEmpty()) recordUnsentConfirmationWarning(clientId, unwarned)
        }
    }

    /**
     * Quem cancelou a fila durante a espera foi OUTRO caminho (a dona pausou, bloqueou ou separou o cliente; o despachante
     * cancelou depois de reivindicar): a linha da confirmação já está CANCELLED e o portão só a vê como adiada. Se o horário
     * segue na agenda (cancelar o horário também cancela a confirmação, e aí não há nada a avisar), a dona precisa saber.
     */
    private suspend fun warnConfirmationsCancelledElsewhere(
        items: List<DispatchItem>,
        fromIndex: Int,
        clientId: String,
        bookedSlots: Map<String, BookedSlot>,
    ) {
        withContext(NonCancellable) {
            val dao = db.dao()
            val lost = items.drop(fromIndex)
                .filter { it.isConfirmation }
                .flatMap { it.confirmationIds.ifEmpty { listOf(it.outboxId) } }
                .filter { id ->
                    val row = dao.outboxMessage(id)
                    row != null && row.state == "CANCELLED" && settings?.isConfirmationWarningRecorded(id) != true &&
                        bookedSlotStillOnAgenda(row.deduplicationKey, bookedSlots[id])
                }
            if (lost.isNotEmpty()) recordUnsentConfirmationWarning(clientId, lost)
        }
    }

    /** Confirmação isolada cancelada porque o próprio horário mudou ou foi cancelado (não por pausa, bloqueio ou cota). */
    private suspend fun confirmationDroppedByBookingChange(
        item: DispatchItem,
        bookedSlots: Map<String, BookedSlot>,
    ): Boolean {
        if (DataMaintenanceLock.isMaintenanceActive || !item.isConfirmation || item.confirmationIds.isNotEmpty()) return false
        val row = db.dao().outboxMessage(item.outboxId) ?: return false
        return row.state == "CANCELLED" && !bookedSlotStillOnAgenda(row.deduplicationKey, bookedSlots[item.outboxId])
    }

    /**
     * O horário que uma confirmação gravada descrevia, tirado DENTRO da transação que a gravou. [warnConfirmationsCancelledElsewhere]
     * compara com a agenda de depois da espera: horário, cliente ou status diferentes é a confirmação VELHA, cancelada de propósito.
     * [status] CANCELLED = é a confirmação DE um cancelamento (o cliente cancelou pelo robô).
     */
    private data class BookedSlot(val startsAtEpochMs: Long, val clientId: String, val status: String)

    /** Retrato do horário de cada confirmação gravada do despacho, pelo ponteiro `|a:<agendamento>` da chave. Sem ponteiro, sem retrato. */
    private suspend fun snapshotBookedSlots(items: List<DispatchItem>): Map<String, BookedSlot> {
        val dao = db.dao()
        val slots = mutableMapOf<String, BookedSlot>()
        items.filter { it.isConfirmation }
            .flatMap { it.confirmationIds.ifEmpty { listOf(it.outboxId) } }
            .forEach { id ->
                val key = dao.outboxMessage(id)?.deduplicationKey ?: return@forEach
                val appointmentId = key.substringAfter(PersistentConversationCoordinator.CONFIRMATION_APPOINTMENT_MARKER, "")
                if (appointmentId.isEmpty()) return@forEach
                val appointment = dao.appointment(appointmentId) ?: return@forEach
                slots[id] = BookedSlot(appointment.startsAtEpochMs, appointment.clientId, appointment.status)
            }
        return slots
    }

    /**
     * A chave `confirm:<evento>|a:<agendamento>` aponta o horário; sem o ponteiro não há como conferir e vale avisar. Com ele, a
     * confirmação perdida é a de um horário que a agenda AINDA tem do jeito que ela o descrevia (mesmo cliente, mesmo horário, mesmo
     * status do retrato):
     *  - confirmação de horário marcado (retrato CONFIRMED) cujo horário foi remarcado, trocado de cliente ou cancelado depois: a
     *    confirmação velha foi cancelada de propósito, não avisa (J2);
     *  - confirmação DE cancelamento (retrato CANCELLED) que não saiu: o cliente acha que o pedido não foi atendido e a dona não
     *    sabe, avisa (decisão da hub, revisão do J5).
     * Sem retrato ([snapshot] nulo) só vale o horário confirmado.
     */
    private suspend fun bookedSlotStillOnAgenda(deduplicationKey: String, snapshot: BookedSlot?): Boolean {
        val appointmentId = deduplicationKey.substringAfter(PersistentConversationCoordinator.CONFIRMATION_APPOINTMENT_MARKER, "")
        if (appointmentId.isEmpty()) return true
        val current = db.dao().appointment(appointmentId) ?: return false
        if (snapshot == null) return current.status == "CONFIRMED"
        return current.startsAtEpochMs == snapshot.startsAtEpochMs &&
            current.clientId == snapshot.clientId &&
            current.status == snapshot.status &&
            snapshot.status in setOf("CONFIRMED", "CANCELLED")
    }

    /** A cliente disse algo que pode mudar o combinado? Reagir com 👍 ao resumo não é pedir mudança. */
    private fun clientSpoke(event: OperationalEvent): Boolean =
        !event.own && !(event.media && OperationalNotificationParser.isPlainReaction(event.body))

    private fun confirms(event: OperationalEvent): Boolean = isClearYes(event.body) || menuOptionNumber(event.body) == 1

    /**
     * A cliente escreveu algo que não vai ter resposta. O histórico que o robô já viu (o 1 de uma etapa anterior segue na
     * notificação) não conta. Um "sim" claro ou o 1 também não, nem a figurinha ou o "obrigado" depois dele: ele mesmo
     * ainda pode valer.
     */
    private suspend fun forgetSentBeforeUnanswered(conversationId: String, dropped: List<OperationalEvent>) {
        val clientEvents = dropped.filter(::clientSpoke)
        if (clientEvents.isEmpty()) return
        val seen = loadInboundReceivedAtByKeys(db, clientEvents.map { it.eventKey })
        val unseen = clientEvents.filter { it.eventKey !in seen }.sortedBy { it.timestamp }
        val confirmation = unseen.indexOfLast { !it.media && confirms(it) }
        val last = unseen.filterIndexed { i, event ->
            val changesNothing = event.media || splitGreeting(event.body).whole != null && REFUSAL_SIGNS.none { it in event.body }
            !(changesNothing && confirmation in 0 until i) && (event.media || !confirms(event))
        }.lastOrNull() ?: return
        db.dao().forgetOutboxSentBefore(conversationId, last.timestamp)
    }

    private suspend fun recordIgnoredInbound(
        conversationId: String,
        ignoredInbound: List<OperationalEvent>,
        currentTime: Long,
        bindingToSave: ConversationBinding? = null,
        unanswered: List<OperationalEvent> = ignoredInbound,
    ) {
        if (ignoredInbound.isEmpty() && bindingToSave == null) return
        if (!snapshotCurrent()) throw StaleBatchException()
        val dao = db.dao()
        for (event in ignoredInbound) {
            val isNew = dao.insertEvent(InboundEventEntity(event.eventKey, currentTime)) != -1L
            if (isNew && event in unanswered && clientSpoke(event)) dao.forgetOutboxSentAt(conversationId)
        }
        if (bindingToSave != null) {
            dao.saveMessagingBinding(bindingToSave)
        }
    }

    private data class CombinedNoticeOutcome(
        val items: List<DispatchItem>,
        val uncombinableConfirmationIds: List<String>,
    )

    /**
     * Conversa esperando o barbeiro: a confirmação do horário e o aviso do pedido são UMA mensagem. Duas respostas em seguida
     * perderiam a segunda (o WhatsApp troca ou fecha a notificação depois da primeira).
     * Se não houver aviso ou o texto combinado passar do limite seguro de envio, devolve as confirmações não combináveis
     * para serem canceladas na transação com aviso à dona (nunca ficam presas em PENDING).
     */
    private fun confirmationsInsideNotice(
        items: List<DispatchItem>,
        bodiesById: Map<String, String>,
    ): CombinedNoticeOutcome {
        val notice = items.firstOrNull { it.isNotice }
            ?: return CombinedNoticeOutcome(
                items = items.filterNot { it.isConfirmation },
                uncombinableConfirmationIds = items.filter { it.isConfirmation }.map { it.outboxId },
            )
        val confirmations = items.filter { it.isConfirmation && !it.isNotice }
        if (confirmations.isEmpty()) return CombinedNoticeOutcome(items, emptyList())
        val noticeBody = bodiesById[notice.outboxId].orEmpty()
        val confirmationBodies = confirmations.map { bodiesById[it.outboxId].orEmpty() }
        val fits = OutboxDispatcher.combinedFitsLimit(confirmationBodies, noticeBody)
        val effectiveNotice = if (fits) {
            notice.copy(isConfirmation = true, confirmationIds = confirmations.map { it.outboxId })
        } else {
            notice.copy(isConfirmation = false, confirmationIds = emptyList())
        }
        return CombinedNoticeOutcome(
            items = listOf(effectiveNotice) + items.filter { it !== notice && it !in confirmations },
            uncombinableConfirmationIds = if (fits) emptyList() else confirmations.map { it.outboxId },
        )
    }

    /**
     * Coleta para o aviso único à dona uma conversa cujas mensagens nascidas no escuro passaram de 60 min.
     * Respeita todas as travas do robô: snapshot atual, Android suportado, robô ligado sem pausa geral, licença,
     * conversa não bloqueada/pausada/em espera do barbeiro e nenhuma fala humana própria cobrindo a mensagem.
     */
    private suspend fun maybeCollectBlindOverdue(
        batch: OperationalBatch,
        blindOverdueEvents: List<OperationalEvent>,
        carriedOwnEvents: List<OperationalEvent>,
        currentTime: Long,
        blindFrom: Long,
        blindUntil: Long,
    ): Boolean {
        if (blindOverdueEvents.isEmpty() || blindUntil <= 0L) return false
        if (!snapshotCurrent()) return false
        if (!isAndroidSupportedForRobot(sdkInt)) return false
        if (settings != null && (!settings.operationalEnabled || settings.paused)) return false
        if (!enabled()) return false
        val latestOverdueAt = blindOverdueEvents.maxOf { it.timestamp }
        val outboxOwnCutoff = activeOwnSpeechCutoff(currentTime)
        val ownCutoff = (latestOverdueAt - PAUSE_AUTO_RESUME_MS).coerceAtLeast(0L)
        val ownCandidates = (batch.events.asSequence() + carriedOwnEvents.asSequence())
            .filter { it.own && it.timestamp > outboxOwnCutoff && it.timestamp <= currentTime && it.timestamp >= ownCutoff }
        for (own in ownCandidates) {
            if (isHumanOwnSpeech(batch.identityHash, own)) return false
        }
        val dao = db.dao()
        val binding = dao.messagingBinding(batch.identityHash)
        val session = dao.conversation(batch.identityHash)
        if (binding != null) {
            if (binding.blocked) return false
            val pauseExpiredBeforeOverdue = pauseExpired(binding, latestOverdueAt, session) &&
                pauseExpired(binding, currentTime, session)
            if (binding.paused && !pauseExpiredBeforeOverdue) return false
            val clientId = binding.clientId
            if (clientId != null &&
                (dao.client(clientId) == null || dao.bindingsForClient(clientId).any { it.conversationId != batch.identityHash })
            ) {
                return false
            }
            val minRelevantTimestamp = maxOf(
                effectiveClockMark(binding.automationSince, currentTime),
                effectiveClockMark(binding.lastProcessedAt, currentTime),
            )
            if (blindOverdueEvents.none { it.timestamp > minRelevantTimestamp }) return false
        }
        val pauseExpiredForHuman = binding != null &&
            pauseExpired(binding, latestOverdueAt, session) &&
            pauseExpired(binding, currentTime, session)
        if (session != null && (session.paused || (session.step == "HUMAN" && !pauseExpiredForHuman))) return false
        val client = binding?.clientId?.let { dao.client(it) }
        val nameBinding = when {
            binding == null -> ConversationBinding(
                conversationId = batch.identityHash,
                displayLabel = safeTake(batch.displayLabel, 120),
                clientId = null,
                paused = false,
                lastSeenAt = currentTime,
                automationSince = 0L,
                lastProcessedAt = 0L,
                blocked = false,
                invalidStreak = 0,
                pausedAt = 0L,
            )
            (binding.displayLabel.isBlank() || binding.displayLabel == "Conversa") &&
                batch.displayLabel.isNotBlank() && batch.displayLabel != "Conversa" ->
                binding.copy(displayLabel = safeTake(batch.displayLabel, 120))
            else -> binding
        }
        val displayName = safeConversationName(nameBinding, client)
        try {
            onBlindOverdue(batch.identityHash, displayName, blindFrom)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // O aviso é um extra: nunca pausa nem derruba o robô.
            Log.w(TAG, "aviso de cliente sem resposta na queda falhou: ${error.javaClass.simpleName}")
        }
        return true
    }

    private suspend fun runContinuePostCommit(
        conversationId: String,
        txResult: ContinueTxResult,
    ) {
        var firstError: Throwable? = null
        suspend fun runStep(step: suspend () -> Unit) {
            try {
                step()
            } catch (vm: VirtualMachineError) {
                throw vm
            } catch (error: Throwable) {
                firstError = mergePostCommitError(firstError, error)
            }
        }
        if (txResult.expiredConfirmationIds.isNotEmpty()) {
            runStep {
                recordUnsentConfirmationWarning(
                    txResult.expiredConfirmationClientId,
                    txResult.expiredConfirmationIds,
                )
            }
        }
        if (txResult.droppedConfirmationIds.isNotEmpty()) {
            runStep {
                recordUnsentConfirmationWarning(
                    txResult.droppedConfirmationClientId,
                    txResult.droppedConfirmationIds,
                )
            }
        }
        if (txResult.unsentConfirmationIds.isNotEmpty()) {
            runStep {
                recordUnsentConfirmationWarning(
                    txResult.unsentConfirmationClientId,
                    txResult.unsentConfirmationIds,
                )
            }
        }
        if (txResult.ownerNotices.isNotEmpty()) {
            runStep { deliverOwnerNotices(txResult.ownerNotices) }
        }
        when (val txOutcome = txResult.outcome) {
            TransactionOutcome.GlobalQuotaPaused ->
                runStep { settings?.pauseForGlobalHourlyLimit() }
            is TransactionOutcome.ConversationQuotaPaused ->
                runStep {
                    settings?.recordConversationQuotaPause(
                        conversationId,
                        txOutcome.reason,
                        txOutcome.generation,
                    )
                }
            else -> Unit
        }
        val error = firstError
        if (error != null) throw error
    }

    private fun mergePostCommitError(current: Throwable?, next: Throwable): Throwable {
        if (current == null) return next
        return if (current !is CancellationException && next is CancellationException) {
            addSuppressedToSameClassRoot(next, current)
            next
        } else {
            addSuppressedToSameClassRoot(current, next)
            current
        }
    }

    // Os avisos já coletados após o commit do bloqueio pelo nome saem sempre em NonCancellable,
    // mesmo sem cancelamento prévio em `observe`; cada bloco isola erro não-VME e preserva a raiz.
    internal suspend fun runObserveWithLabelBlockDelivery(
        observe: suspend () -> Unit,
        observedLeftWaiting: MutableList<String>,
        labelBlockedClientId: () -> String?,
        labelBlockedConfirmations: () -> List<OutboxEntity>,
    ) {
        var observeCancelled: CancellationException? = null
        try {
            observe()
        } catch (cancelled: CancellationException) {
            observeCancelled = cancelled
        }
        var primaryError: Throwable? = observeCancelled
        val confirmations = labelBlockedConfirmations()
        if (confirmations.isNotEmpty()) {
            val warnBlock: suspend () -> Unit = {
                val unwarned = confirmations
                    .filter { settings?.isConfirmationWarningRecorded(it.id) != true }
                    .map { it.id }
                    .distinct()
                if (unwarned.isNotEmpty()) {
                    val clientId = labelBlockedClientId()?.takeIf { it.isNotBlank() }
                    recordUnsentConfirmationWarning(clientId, unwarned)
                }
            }
            var warnError: Throwable? = null
            val vmError: VirtualMachineError? = withContext(NonCancellable) {
                try {
                    warnBlock()
                    null
                } catch (vm: VirtualMachineError) {
                    vm
                } catch (error: Throwable) {
                    warnError = error
                    null
                }
            }
            if (vmError != null) throw vmError
            warnError?.let { error ->
                primaryError = mergePostCommitError(primaryError, error)
            }
        }
        if (observedLeftWaiting.isNotEmpty()) {
            val leftWaitingNotices = observedLeftWaiting.map {
                OwnerNotice.LeftWaiting(it, resetThrottle = true)
            }
            var noticeError: Throwable? = null
            val vmError: VirtualMachineError? = try {
                withContext(NonCancellable) {
                    try {
                        deliverOwnerNotices(leftWaitingNotices)
                        null
                    } catch (vm: VirtualMachineError) {
                        vm
                    } catch (error: Throwable) {
                        noticeError = error
                        null
                    }
                }
            } finally {
                observedLeftWaiting.clear()
            }
            if (vmError != null) throw vmError
            noticeError?.let { error ->
                primaryError = mergePostCommitError(primaryError, error)
            }
        }
        val error = primaryError
        if (error != null) throw error
    }

    private suspend fun deliverOwnerNotices(notices: List<OwnerNotice>) {
        var firstCancel: CancellationException? = null
        for (notice in consolidateOwnerNotices(notices)) {
            try {
                onOwnerNotice(notice)
            } catch (cancelled: CancellationException) {
                val primary = firstCancel
                if (primary == null) {
                    firstCancel = cancelled
                } else {
                    addSuppressedToSameClassRoot(primary, cancelled)
                }
            } catch (error: Exception) {
                // O aviso é um extra: nunca pausa nem derruba o robô.
                Log.w(TAG, "aviso ao dono falhou: ${error.javaClass.simpleName}")
            }
        }
        if (firstCancel != null) throw firstCancel
    }

    private fun recordSilence(reason: String) {
        settings?.diagnostic(reason)
    }

    internal suspend fun recordFutureSkewSilence(batch: OperationalBatch) {
        if (settings != null && hasUnseenClientTextEvent(db, batch.events)) {
            recordSilence(FUTURE_TIMESTAMP_SILENCE_REASON)
        }
    }

    /**
     * A notificação foi fechada: cancela as confirmações que ainda esperam na fila (PENDING) para não reenviar tarde nem
     * duplicar aviso, e avisa a dona apenas para os IDs efetivamente cancelados. Cancelar o horário, remarcá-lo ou trocar o
     * cliente (BookingStore) cancela a confirmação junto, então `cancelOutboxById` retorna 0 e nenhuma confirmação perdida é
     * avisada. Uma confirmação DE cancelamento fica PENDING e é encerrada/avisada como qualquer outra.
     */
    private suspend fun recordDismissedConfirmationIfNeeded(
        clientId: String,
        items: List<DispatchItem>,
        fromIndex: Int,
    ) {
        withContext(NonCancellable) {
            val candidateIds = items.drop(fromIndex)
                .filter { it.isConfirmation }
                .flatMap { item -> item.confirmationIds.ifEmpty { listOf(item.outboxId) } }
                .distinct()
            if (candidateIds.isEmpty()) return@withContext
            val cancelledIds = db.withTransaction {
                val dao = db.dao()
                candidateIds.filter { id ->
                    val row = dao.outboxMessage(id)
                    row != null && row.state == "PENDING" && dao.cancelOutboxById(id) == 1
                }
            }
            if (cancelledIds.isEmpty()) return@withContext
            val unwarnedIds = cancelledIds.filter { settings?.isConfirmationWarningRecorded(it) != true }
            if (unwarnedIds.isEmpty()) return@withContext
            recordUnsentConfirmationWarning(clientId, unwarnedIds)
        }
    }

    private suspend fun recordUnsentConfirmationWarning(
        clientId: String?,
        warnedOutboxIds: Collection<String> = emptyList(),
    ) {
        val currentSettings = settings ?: return
        withContext(NonCancellable) {
            val clientName = clientId?.let { db.dao().client(it)?.name?.trim()?.takeIf { name -> name.isNotBlank() } }
            waitWhileSecretStoreBusy { currentSettings.dismissedWarningsTemporarilyUnavailable() }
            if (warnedOutboxIds.isNotEmpty()) {
                currentSettings.recordUnsentConfirmationWarningIfNew(clientName, warnedOutboxIds, now())
            } else {
                val message = unsentConfirmationWarningMessage(clientName)
                if (currentSettings.recordDismissedConfirmationWarning(message, now(), warnedOutboxIds)) {
                    currentSettings.diagnostic(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC)
                }
            }
        }
    }

    private data class CancelledConfirmations(
        val clientId: String,
        val ids: List<String>,
    )

    /** Cancela as confirmações vencidas e avisa a dona, mesmo que o serviço seja encerrado durante a gravação. Nulo: nada a avisar. */
    private suspend fun cancelExpiredPendingConfirmations(
        conversationId: String,
        expiredOutboxIds: Set<String>,
    ): CancelledConfirmations? = db.runCommittedTransaction<CancelledConfirmations?>(
        needsPostCommit = { it != null },
        postCommit = { lost ->
            if (lost != null) recordUnsentConfirmationWarning(lost.clientId.takeIf { it.isNotBlank() }, lost.ids)
        },
    ) {
        val dao = db.dao()
        val binding = dao.messagingBinding(conversationId)
        if (binding?.blocked == true) return@runCommittedTransaction null
        val cancelledIds = mutableListOf<String>()
        for (row in dao.pendingConfirmations(conversationId)) {
            if (row.id in expiredOutboxIds &&
                dao.cancelOutboxById(row.id) == 1 &&
                settings?.isConfirmationWarningRecorded(row.id) != true
            ) {
                cancelledIds += row.id
            }
        }
        if (cancelledIds.isEmpty()) return@runCommittedTransaction null
        val clientId = binding?.clientId ?: dao.conversation(conversationId)?.clientId ?: ""
        CancelledConfirmations(clientId, cancelledIds)
    }

    /**
     * O dono falou de verdade nesta fala própria? Anexo REAL dele (a notificação traz mime/uri) sempre vale: o robô nunca
     * envia anexo. Qualquer outra coisa, inclusive texto que só COMEÇA com um marcador do WhatsApp ("📍 Endereço..."),
     * vale só se NÃO for o eco de algo que o robô enviou: sem essa comparação, o eco de uma resposta do robô que começa
     * com marcador calava a conversa com "Você respondeu".
     */
    private suspend fun isHumanOwnSpeech(conversationId: String, event: OperationalEvent): Boolean {
        if (event.media && !event.mediaFromBodyOnly) return true
        return !isRobotEcho(conversationId, event.body)
    }

    private suspend fun isRobotEcho(conversationId: String, body: String): Boolean {
        val normalized = normalizeBody(body)
        if (normalized.isEmpty()) return false
        return db.dao().outboxForConversation(conversationId, ROBOT_ECHO_LOOKBACK).any { row ->
            // A confirmation cancelled while adapter.send is in flight leaves the row CANCELLED (attempts > 0)
            // even though the message already went out; recognize its own echo so the chat is not paused as human.
            val echoCandidate = row.state == "SENT" ||
                row.state == "UNCERTAIN" ||
                (row.state == "FAILED" && row.attempts > 0) ||
                (row.state == "CANCELLED" &&
                    row.attempts > 0 &&
                    (row.deduplicationKey.startsWith(PersistentConversationCoordinator.CONFIRMATION_DEDUP_PREFIX) ||
                        HumanWaiting.isNotice(row.deduplicationKey)))
            if (!echoCandidate) return@any false
            val sentDelivered = if (row.body.length > MAX_OUTBOUND_BODY_LENGTH) truncateOutboundBody(row.body) else row.body
            matchesNormalizedOutboundEcho(normalized, normalizeBody(sentDelivered)) ||
                (row.body.length > MAX_OUTBOUND_BODY_LENGTH && normalizeBody(row.body) == normalized)
        }
    }

    /** "1", "1." e "opção 1" são a mesma escolha: contam como repetição. */
    private fun normalizeRepeatBody(body: String): String =
        menuOptionNumber(body)?.toString() ?: body.trim().lowercase(Locale.ROOT)

    private data class PendingConfirmationsResult(
        val eligible: List<OutboxEntity>,
        val cancelledUnwarnedIds: List<String>,
    )

    private suspend fun eligiblePendingConfirmations(
        conversationId: String,
        batchOutboxIds: Set<String>,
    ): PendingConfirmationsResult {
        val dao = db.dao()
        val eligible = mutableListOf<OutboxEntity>()
        val cancelledUnwarnedIds = mutableListOf<String>()
        for (row in dao.pendingConfirmations(conversationId)) {
            if (row.id in batchOutboxIds) {
                if (row.attempts < 3) eligible += row
            } else if (dao.cancelOutboxById(row.id) == 1 &&
                settings?.isConfirmationWarningRecorded(row.id) != true
            ) {
                cancelledUnwarnedIds += row.id
            }
        }
        return PendingConfirmationsResult(eligible, cancelledUnwarnedIds)
    }

    private suspend fun blocked(conversationId: String, expectedClient: String, generation: Long): Boolean {
        if (externallyBlocked(conversationId, expectedClient, generation)) return true
        val session = db.dao().conversation(conversationId)
        return session != null && (session.clientId != expectedClient || session.paused || session.step == "HUMAN")
    }

    private suspend fun externallyBlocked(conversationId: String, expectedClient: String, generation: Long): Boolean {
        if (!enabledInTx() || !snapshotCurrent()) return true
        val dao = db.dao()
        val current = dao.messagingBinding(conversationId) ?: return true
        if (current.blocked || current.paused || current.clientId != expectedClient || current.automationSince != generation ||
            dao.client(expectedClient) == null || dao.bindingsForClient(expectedClient).any { it.conversationId != conversationId }) return true
        val session = dao.conversation(conversationId)
        return session != null && session.clientId != expectedClient
    }

    private suspend fun dispatchBlocked(conversationId: String, expectedClient: String, generation: Long, notice: Boolean = false): Boolean {
        if (settings != null && (settings.paused || !settings.operationalEnabled)) return true
        if (!enabled() && !listenerDroppedWhileOn()) return true
        return bindingBlocksDispatch(conversationId, expectedClient, generation, notice)
    }

    private suspend fun dispatchBlockedInTransaction(conversationId: String, expectedClient: String, generation: Long, notice: Boolean = false): Boolean {
        if (settings != null && (settings.isPausedAsStored() || !settings.operationalEnabled)) return true
        if (!enabledInTx() && !listenerDroppedWhileOnInTransaction()) return true
        return bindingBlocksDispatch(conversationId, expectedClient, generation, notice)
    }

    private suspend fun bindingBlocksDispatch(conversationId: String, expectedClient: String, generation: Long, notice: Boolean): Boolean {
        val dao = db.dao()
        val current = dao.messagingBinding(conversationId) ?: return true
        if (current.blocked || current.paused || current.clientId != expectedClient || current.automationSince != generation ||
            dao.client(expectedClient) == null || dao.bindingsForClient(expectedClient).any { it.conversationId != conversationId }) return true
        val session = dao.conversation(conversationId)
        if (notice) return session == null || session.clientId != expectedClient || session.paused || session.step != "HUMAN"
        return session != null && (session.clientId != expectedClient || session.paused || session.step == "HUMAN")
    }

    private suspend fun evaluateDispatchGateLocked(
        outboxId: String,
        expectedClient: String,
        generation: Long,
        hasConfirmationAhead: Boolean,
        confirmationIds: List<String> = emptyList(),
    ): DispatchGate {
        if (DataMaintenanceLock.isMaintenanceActive) return DispatchGate.Defer()
        val dao = db.dao()
        val row = dao.outboxMessage(outboxId) ?: return DispatchGate.Defer()
        if (row.state != "PENDING" || row.attempts >= 3) return DispatchGate.Defer()
        val current = dao.messagingBinding(row.conversationId)
            ?: return DispatchGate.Cancel("Conversa sem vínculo disponível; o robô não respondeu")
        if (current.blocked) {
            return DispatchGate.Cancel("Conversa bloqueada; o robô não responde")
        }
        if (current.paused) {
            return DispatchGate.Cancel("Conversa com você; o robô volta 1 hora depois da sua última mensagem, ou quando você devolver")
        }
        if (current.clientId != expectedClient || current.automationSince != generation) {
            return DispatchGate.Cancel("Vínculo da conversa mudou; o robô não respondeu")
        }
        if (dao.client(expectedClient) == null) {
            return DispatchGate.Cancel("Vínculo da conversa sem cliente cadastrado; o robô não respondeu")
        }
        if (dao.bindingsForClient(expectedClient).any { it.conversationId != row.conversationId }) {
            return DispatchGate.Cancel("Cliente ligado a mais de uma conversa; o robô pausou por segurança")
        }
        val session = dao.conversation(row.conversationId)
        if (HumanWaiting.isNotice(row.deduplicationKey)) {
            // Aviso/lembrete do pedido de barbeiro: só sai com a conversa AINDA esperando o barbeiro (HUMAN, sem pausa do dono).
            // Se o dono devolveu (sessão apagada) ou o barbeiro respondeu (pausa), o aviso ficou velho e é cancelado.
            if (session == null || session.clientId != expectedClient || session.paused || session.step != "HUMAN") {
                return DispatchGate.Cancel("Conversa com você; o robô volta 1 hora depois da sua última mensagem, ou quando você devolver")
            }
        } else if (session != null && (session.clientId != expectedClient || session.paused || session.step == "HUMAN")) {
            val reason = if (session.clientId != expectedClient) {
                "Vínculo da conversa mudou; o robô não respondeu"
            } else {
                "Conversa com você; o robô volta 1 hora depois da sua última mensagem, ou quando você devolver"
            }
            return DispatchGate.Cancel(reason)
        }
        if (settings != null && (settings.paused || !settings.operationalEnabled)) {
            return DispatchGate.Cancel("Robô desligado; não respondeu")
        }
        if (!enabled()) {
            return if (listenerDroppedWhileOn()) {
                DispatchGate.Defer()
            } else {
                DispatchGate.Cancel("Robô desligado; não respondeu")
            }
        }
        if (!snapshotCurrent()) {
            return DispatchGate.Defer(needsDismissedCheck = hasConfirmationAhead)
        }
        val gateNow = now()
        val maxRetryAt = buildList {
            if (row.nextAttemptAt > gateNow) add(row.nextAttemptAt)
            for (partnerId in confirmationIds.distinct()) {
                if (partnerId == outboxId) continue
                dao.outboxMessage(partnerId)?.takeIf {
                    it.state == "PENDING" && it.attempts < 3 && it.nextAttemptAt > gateNow
                }?.nextAttemptAt?.let(::add)
            }
        }.maxOrNull()
        if (maxRetryAt != null) return DispatchGate.Defer(retryAt = maxRetryAt)
        return DispatchGate.Ready
    }

    private sealed interface DispatchGate {
        data object Ready : DispatchGate
        data class Defer(val needsDismissedCheck: Boolean = false, val retryAt: Long? = null) : DispatchGate
        data class Cancel(val reason: String) : DispatchGate
    }

    private class DispatchState(
        val capturedEpoch: Long,
        val binding: ConversationBinding,
        val items: List<DispatchItem>,
        val bookedSlots: Map<String, BookedSlot>,
        val expectedClient: String = requireNotNull(binding.clientId),
        val generation: Long = binding.automationSince,
        var finalResult: SendResult? = null,
        var cancelledConfirmationResult: SendResult? = null,
        var anySent: Boolean = false,
        var paced: Boolean = false,
        val cancelledPromptIndices: HashSet<Int> = HashSet(),
    )

    private sealed interface DispatchStep {
        data class Finished(val result: SendResult?) : DispatchStep
        data class NeedsPacing(
            val state: DispatchState,
            val index: Int,
            val item: DispatchItem,
        ) : DispatchStep
        data class NeedsDismissedCheck(
            val state: DispatchState,
            val index: Int,
            val item: DispatchItem,
            val insideCancellationGuard: Boolean,
            val warnCancelledAfter: Boolean,
            val returnResult: SendResult?,
            val useReturnResult: Boolean,
            val retryAt: Long? = null,
        ) : DispatchStep
    }

    private sealed interface PhaseAResult {
        data class Step(val step: DispatchStep) : PhaseAResult
        data class ReadAgenda(
            val capturedEpoch: Long,
            val fonte: ContatosFonte,
            val currentTime: Long,
            val blindFrom: Long,
            val blindUntil: Long,
            val blindOverdueEvents: List<OperationalEvent>,
            val oldestAnsweredClient: Long?,
            val events: List<OperationalEvent>,
            val carriedOwn: List<OperationalEvent>,
            val eventsAndCarried: List<OperationalEvent>,
            val expiredOutboxIds: Set<String>,
            val wasEnabled: Boolean,
            val bindings: ConversationBindings,
            val observedLeftWaiting: MutableList<String>,
            val labelBlockedClientId: () -> String?,
            val labelBlockedConfirmations: () -> List<OutboxEntity>,
        ) : PhaseAResult
    }

    /**
     * [confirmationIds]: confirmações de horário já gravado que saem NA MESMA mensagem deste aviso (só com [isNotice]); o item
     * conta como confirmação ([isConfirmation]) para o resto do despacho, mas o gate é o do aviso (conversa esperando o barbeiro).
     */
    private data class DispatchItem(
        val outboxId: String,
        val isConfirmation: Boolean,
        val isNotice: Boolean = false,
        val confirmationIds: List<String> = emptyList(),
    )

    private data class ContinueTxResult(
        val outcome: TransactionOutcome,
        val expiredConfirmationClientId: String? = null,
        val expiredConfirmationIds: List<String> = emptyList(),
        val droppedConfirmationClientId: String? = null,
        val droppedConfirmationIds: List<String> = emptyList(),
        val unsentConfirmationClientId: String? = null,
        val unsentConfirmationIds: List<String> = emptyList(),
        val ownerNotices: List<OwnerNotice> = emptyList(),
    )

    private data class StaleOwnerSpeechOutcome(
        val clientId: String? = null,
        val unsentConfirmationIds: List<String> = emptyList(),
        val leftWaiting: Boolean = false,
    )

    private data class StaleCancelledConfirmations(
        val clientId: String? = null,
        val cancelledIds: List<String> = emptyList(),
    )

    private sealed interface TransactionOutcome {
        data object Nothing : TransactionOutcome
        data class Silent(val reason: String) : TransactionOutcome
        data object GlobalQuotaPaused : TransactionOutcome
        data class ConversationQuotaPaused(val reason: OperationalQuotaResult, val generation: Long) : TransactionOutcome
        data class Dispatch(
            val binding: ConversationBinding,
            val items: List<DispatchItem>,
            val carriedOutboxId: String? = null,
            /** O horário de cada confirmação, tirado na MESMA transação que a gravou (a dona não remarca entre o commit e o retrato). */
            val bookedSlots: Map<String, BookedSlot> = emptyMap(),
            val diagnosticReason: String? = null,
        ) : TransactionOutcome
    }
    private class StaleBatchException : RuntimeException()

    /**
     * Pausa por limite: conta 1 hora da pausa, MENOS quando o cliente pediu o barbeiro e ainda espera (sessão HUMAN):
     * o vínculo não estava pausado, então ninguém respondeu o pedido; pausedAt = 0 nunca volta sozinho. Quando o barbeiro
     * responder, a fala dele grava a hora (ver [ConversationBindings.pause]). Parada pela 3ª mensagem não entendida
     * ([isLoopBreakerHumanWait]) não muda: já está calada e já tem a hora da volta.
     */
    private suspend fun pauseForConversationQuota(binding: ConversationBinding, currentTime: Long) {
        val dao = db.dao()
        val session = dao.conversation(binding.conversationId)
        if (isLoopBreakerHumanWait(binding, session)) return
        val nextStreak = maxOf(binding.invalidStreak, LOOP_BREAKER_LIMIT)
        val pausedAt = if (session?.step == "HUMAN") 0L else currentTime
        dao.saveMessagingBinding(binding.copy(paused = true, invalidStreak = nextStreak, pausedAt = pausedAt))
    }

    companion object {
        private const val TAG = "OperationalMessageProcessor"
        // The service may be recreated while a callback is finishing. Serialize all instances in this process.
        private val processorMutex = Mutex()
        internal const val LOOP_BREAKER_LIMIT = 3
        private const val NOT_UNDERSTOOD_REASON =
            "O cliente mandou mensagens que o robô não entendeu; a conversa precisa de você"
        internal const val FUTURE_SKEW_BUFFER_MS = 50L
        internal const val FUTURE_TIMESTAMP_SILENCE_REASON =
            "Mensagem com horário adiantado em relação ao relógio; o robô não respondeu"
        private const val ROBOT_ECHO_LOOKBACK = 30
        private const val MIN_TRUNCATED_ECHO_EXPAND_PREFIX_LENGTH = 60
        private const val MIN_TRUNCATED_ECHO_ELLIPSIS_PREFIX_LENGTH = 120
        private val IDENTITY_HASH_REGEX = Regex("wa:[0-9a-f]{64}")
        private val HORIZONTAL_SPACES = Regex("[ \\t\\u00A0\\u202F]+")
        private val REPEATED_BLANK_LINES = Regex("\n{3,}")
        private val EXPAND_TRUNCATION_SUFFIX = Regex(
            "(?i)(?:\\.{3}|\\u2026)\\s*(?:ler\\s+mais|read\\s+more|ver\\s+mais|see\\s+more|leer\\s+m[aáAÁ]s)\\z",
        )

        /**
         * Confere se [receivedBody] (vindo da notificação como fala própria) corresponde ao [sentBody] entregue
         * pelo robô: aceita igualdade exata após normalização e também o truncamento aplicado pelo Android/WhatsApp
         * em mensagens longas (`"… Ler mais"`, `"... Read more"`, `"… Ver mais"`, etc. com piso de 60 chars, ou
         * reticências puras `"..."` / `"…"` com piso de 120 chars), protegendo contra falso eco em falas do dono.
         */
        internal fun matchesOutboundEcho(receivedBody: String, sentBody: String): Boolean =
            matchesNormalizedOutboundEcho(normalizeBody(receivedBody), normalizeBody(sentBody))

        private fun matchesNormalizedOutboundEcho(received: String, sent: String): Boolean {
            if (received.isEmpty() || sent.isEmpty()) return false
            if (received == sent) return true
            if (sent.length <= received.length) return false

            val expandMatch = EXPAND_TRUNCATION_SUFFIX.find(received)
            if (expandMatch != null) {
                val prefix = stripTrailingTruncationArtifacts(received.substring(0, expandMatch.range.first))
                return prefix.length >= MIN_TRUNCATED_ECHO_EXPAND_PREFIX_LENGTH && sent.startsWith(prefix)
            }

            val ellipsisTrimmed = when {
                received.endsWith("...") -> received.dropLast(3)
                received.endsWith("\u2026") -> received.dropLast(1)
                else -> return false
            }
            val prefix = stripTrailingTruncationArtifacts(ellipsisTrimmed)
            return prefix.length >= MIN_TRUNCATED_ECHO_ELLIPSIS_PREFIX_LENGTH && sent.startsWith(prefix)
        }

        private fun stripTrailingTruncationArtifacts(text: String): String {
            var end = text.length
            while (end > 0) {
                val ch = text[end - 1]
                if (ch.isWhitespace() || ch.isHighSurrogate() || ch == '\uFFFD') {
                    end--
                } else {
                    break
                }
            }
            return if (end == text.length) text else text.substring(0, end)
        }

        private fun normalizeBody(body: String): String =
            body
                .replace("\r\n", "\n")
                .replace("\r", "\n")
                .filterNot { it == '*' || it == '_' || it == '~' || it == '`' || it == '\uFE0F' }
                .split('\n')
                .joinToString("\n") { line -> line.replace(HORIZONTAL_SPACES, " ").trim() }
                .replace(REPEATED_BLANK_LINES, "\n\n")
                .trim()
    }
}

private const val SQLITE_IN_CHUNK_SIZE = 500

private suspend fun loadInboundReceivedAtByKeys(
    db: AppDatabase,
    keys: Collection<String>,
): Map<String, Long> {
    if (keys.isEmpty()) return emptyMap()
    val distinctKeys = keys.distinct()
    val dao = db.dao()
    val result = HashMap<String, Long>(distinctKeys.size)
    if (distinctKeys.size <= SQLITE_IN_CHUNK_SIZE) {
        for (row in dao.inboundEventsByKeys(distinctKeys)) {
            result[row.eventKey] = row.receivedAt
        }
        return result
    }
    for (chunk in distinctKeys.chunked(SQLITE_IN_CHUNK_SIZE)) {
        for (row in dao.inboundEventsByKeys(chunk)) {
            result[row.eventKey] = row.receivedAt
        }
    }
    return result
}

private suspend fun loadOutboxByIds(
    db: AppDatabase,
    ids: Collection<String>,
): Map<String, OutboxEntity> {
    if (ids.isEmpty()) return emptyMap()
    val distinctIds = ids.distinct()
    val dao = db.dao()
    val result = HashMap<String, OutboxEntity>(distinctIds.size)
    if (distinctIds.size <= SQLITE_IN_CHUNK_SIZE) {
        for (row in dao.outboxMessagesByIds(distinctIds)) {
            result[row.id] = row
        }
        return result
    }
    for (chunk in distinctIds.chunked(SQLITE_IN_CHUNK_SIZE)) {
        for (row in dao.outboxMessagesByIds(chunk)) {
            result[row.id] = row
        }
    }
    return result
}

private suspend fun hasUnseenClientTextEvent(
    db: AppDatabase,
    events: List<OperationalEvent>,
): Boolean {
    val candidateKeys = events.asSequence()
        .filter { !it.own && !it.media }
        .map { it.eventKey }
        .distinct()
        .toList()
    if (candidateKeys.isEmpty()) return false
    val seen = loadInboundReceivedAtByKeys(db, candidateKeys)
    return candidateKeys.any { it !in seen }
}

internal suspend fun resolveOperationalReceivedAt(
    db: AppDatabase,
    events: List<OperationalEvent>,
    inMemory: Map<String, Long>,
): Map<String, Long> {
    val keysToLoad = mutableListOf<String>()
    for (event in events) {
        if (event.eventKey.isBlank()) continue
        val existing = inMemory[event.eventKey]
        // Se já chegou fresco na memória, o prazo de 30 min já está ativo: não precisa consultar o banco.
        if (existing != null && existing - event.timestamp <= OperationalEventAge.ARRIVAL_LIMIT_MS) continue
        keysToLoad += event.eventKey
    }
    if (keysToLoad.isEmpty()) return inMemory
    val storedByKey = loadInboundReceivedAtByKeys(db, keysToLoad)
    if (storedByKey.isEmpty()) return inMemory
    val resolved = HashMap<String, Long>(inMemory.size + storedByKey.size).apply { putAll(inMemory) }
    for ((key, stored) in storedByKey) {
        val existing = inMemory[key]
        resolved[key] = if (existing == null) stored else minOf(existing, stored)
    }
    return resolved
}

/** Chaves de texto do cliente cuja resposta `reply:<eventKey>` já está persistida em `PENDING` com tentativas restantes. */
internal suspend fun loadPendingBlindRetryEventKeys(
    db: AppDatabase,
    conversationId: String,
    events: List<OperationalEvent>,
): Set<String> {
    val clientTextEvents = events.filter { !it.own && !it.media && it.eventKey.isNotBlank() }
    if (clientTextEvents.isEmpty()) return emptySet()
    val rows = loadOutboxByIds(db, clientTextEvents.map { "reply:${it.eventKey}" })
    return clientTextEvents.mapNotNullTo(HashSet()) { event ->
        val row = rows["reply:${event.eventKey}"] ?: return@mapNotNullTo null
        event.eventKey.takeIf { row.conversationId == conversationId && row.state == "PENDING" && row.attempts < 3 }
    }
}
