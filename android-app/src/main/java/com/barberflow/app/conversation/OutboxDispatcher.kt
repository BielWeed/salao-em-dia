package com.barberflow.app.conversation

import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.messaging.MAX_OUTBOUND_BODY_LENGTH
import com.barberflow.app.messaging.MessagingAdapter
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.SendResult
import com.barberflow.app.messaging.addSuppressedToSameClassRoot
import com.barberflow.app.messaging.runCommittedTransaction
import com.barberflow.app.messaging.truncateOutboundBody
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Diz, pelo contexto da corrotina, QUAL linha da fila está saindo agora (e, no envio combinado, os ids das confirmações
 * embutidas no texto). O despachante o coloca em volta de `adapter.send`; as camadas de baixo
 * (`ConversationBindings.deliverIfCurrent`) leem para conferir dentro da transação final que a linha e os parceiros
 * seguem reivindicados (`UNCERTAIN`) e para saber se a linha é a única que HUMAN deixa passar.
 * Assim a interface `MessagingAdapter` não muda.
 */
class OutboxSend(
    val outboxId: String,
    val partnerIds: List<String> = emptyList(),
) : AbstractCoroutineContextElement(OutboxSend) {
    /** Marcado imediatamente antes do efeito externo irreversível (`PendingIntent.send()`). */
    val sendStarted: AtomicBoolean = AtomicBoolean(false)

    /** Marcado quando a leitura da bandeja falhou (`Unreadable` / `SecurityException`) antes do envio. */
    val trayUnreadable: AtomicBoolean = AtomicBoolean(false)

    /** Marcado por adaptadores que controlam explicitamente [sendStarted] (ex.: `OperationalAndroidAdapter`). */
    val tracksSendStart: AtomicBoolean = AtomicBoolean(false)

    companion object Key : CoroutineContext.Key<OutboxSend>
}

class OutboxDispatcher(
    private val db: AppDatabase,
    private val adapter: MessagingAdapter,
    private val pauseGate: suspend (String) -> Boolean = { db.dao().settingsValue()?.paused != false },
    private val retryUnavailable: Boolean = false,
    private val now: () -> Long = System::currentTimeMillis,
    private val cancelOnUnavailable: Boolean = false,
    private val deferGate: suspend (String) -> Boolean = { false },
    private val beforeClaim: suspend () -> Unit = {},
) {
    /**
     * HUMAN cala o robô, com UMA exceção: o aviso e o lembrete do pedido de barbeiro (`handoff:`/`wait:`) saem enquanto a
     * conversa ainda está em HUMAN. Esses mesmos, se a conversa já NÃO está mais em HUMAN (o dono devolveu), ficaram velhos
     * e não saem. Qualquer outra linha segue barrada em HUMAN.
     */
    private fun humanBlocks(deduplicationKey: String, step: String?): Boolean =
        if (HumanWaiting.isNotice(deduplicationKey)) step != "HUMAN" else step == "HUMAN"

    /** O aviso reivindicado e as confirmações de horário que foram reivindicadas JUNTO com ele (a mesma mensagem). */
    private class Claim(val message: OutboxEntity, val partners: List<OutboxEntity>)

    /**
     * Despacha a linha [id]. Com [withConfirmations] (só vale se [id] é um aviso do pedido de barbeiro), as confirmações de horário
     * indicadas saem NA MESMA mensagem: confirmação(ões), uma linha em branco e o aviso. É UM envio ao adaptador, e as linhas
     * andam juntas: reivindicadas na mesma transação, devolvidas ou terminadas juntas. O aviso passa a guardar o texto que de
     * fato foi entregue (é com ele que o eco do robô é reconhecido). Uma confirmação que deixou de estar pendente (o dono
     * cancelou o horário enquanto a resposta esperava) fica FORA do texto: o aviso sai sozinho.
     */
    suspend fun dispatch(id: String, withConfirmations: List<String> = emptyList()): SendResult? {
        var remainingConfirmations = withConfirmations
        while (true) {
            beforeClaim()
            // Cancelado durante a reivindicação, a transação ainda pode gravar UNCERTAIN: nada saiu, então a linha volta para a fila.
            var committedClaim: Claim? = null
            val claim = try {
                db.runCommittedTransaction<Claim?>(
                    needsPostCommit = { it != null },
                    postCommit = { committedClaim = it },
                ) {
                    val dao = db.dao()
                    if (DataMaintenanceLock.isMaintenanceActive) return@runCommittedTransaction null
                    val item = dao.outboxMessage(id) ?: return@runCommittedTransaction null
                    val conversation = dao.conversation(item.conversationId)
                    if (pauseGate(item.conversationId) || deferGate(item.conversationId) || conversation?.paused == true ||
                        humanBlocks(item.deduplicationKey, conversation?.step)
                    ) {
                        return@runCommittedTransaction null
                    }
                    val claimedAt = now()
                    val wanted = if (HumanWaiting.isNotice(item.deduplicationKey)) {
                        remainingConfirmations.distinct().filter { it != id }
                    } else {
                        emptyList()
                    }
                    val partnerRows = wanted.mapNotNull { partnerId ->
                        dao.outboxMessage(partnerId)?.takeIf {
                            it.conversationId == item.conversationId &&
                                HumanWaiting.isBookingConfirmation(it.deduplicationKey) &&
                                it.state == "PENDING" &&
                                it.attempts < 3
                        }
                    }
                    // Não separa o aviso de uma confirmação parceira que ainda aguarda backoff.
                    if (partnerRows.any { it.nextAttemptAt > claimedAt }) return@runCommittedTransaction null
                    if (dao.claimOutbox(id, claimedAt) != 1) return@runCommittedTransaction null
                    // Aviso/lembrete adiado: a janela de 10 min conta de quando a linha SAI, não de quando foi criada.
                    HumanWaiting.rekeyedAt(item.conversationId, item.deduplicationKey, claimedAt)?.let { dao.rekeyClaimedOutbox(id, it) }
                    // Se o texto combinado passar do limite seguro (4000), envia SÓ o aviso e mantém a confirmação como linha própria.
                    val partners = if (
                        partnerRows.isNotEmpty() &&
                        combinedFitsLimit(partnerRows.map { it.body }, item.body)
                    ) {
                        partnerRows.filter { partner -> dao.claimOutbox(partner.id, claimedAt) == 1 }
                    } else {
                        emptyList()
                    }
                    Claim(item, partners)
                }
            } catch (cancelled: CancellationException) {
                committedClaim?.let { lost ->
                    withContext(NonCancellable) {
                        try {
                            db.withTransaction {
                                val dao = db.dao()
                                dao.unclaimOutbox(id)
                                for (partner in lost.partners) dao.unclaimOutbox(partner.id)
                            }
                        } catch (unclaimError: Exception) {
                            addSuppressedToSameClassRoot(cancelled, unclaimError)
                        }
                    }
                }
                throw cancelled
            } ?: return null
            val message = claim.message
            val claimedPartners = claim.partners
            var partners: List<OutboxEntity> = claimedPartners
            var bodyOverwritten = false
            suspend fun forGroup(action: suspend (String) -> Unit) {
                action(id)
                for (partner in claimedPartners) action(partner.id)
            }
            suspend fun unclaimGroup(
                targetPartners: List<OutboxEntity>,
                onError: ((Exception) -> Unit)?,
            ) {
                withContext(NonCancellable) {
                    try {
                        db.withTransaction {
                            val dao = db.dao()
                            if (bodyOverwritten) dao.setClaimedOutboxBody(id, message.body)
                            dao.unclaimOutbox(id)
                            for (partner in targetPartners) dao.unclaimOutbox(partner.id)
                        }
                    } catch (error: Exception) {
                        if (onError != null) onError(error) else throw error
                    }
                }
            }
            // Claim before the external side effect. Process death or uncertain failure must never replay it.
            // withContext relança o cancelamento na saída mesmo quando o envio já voltou: guarda o resultado para gravar
            // o estado real (SENT etc.) e só depois devolve o cancelamento. Antes de PendingIntent.send() começar,
            // desfaz o claim em NonCancellable para evitar UNCERTAIN eterno; depois de iniciado, mantém UNCERTAIN.
            var delivered: SendResult? = null
            var cancelledAfterResult: CancellationException? = null
            var activeSend: OutboxSend? = null
            var enteredAdapter = false
            var finishDecisionStarted = false
            var unclaimStarted = false
            val result = try {
                // Consent/license may have changed while the durable claim was being committed.
                if (DataMaintenanceLock.isMaintenanceActive) {
                    unclaimStarted = true
                    unclaimGroup(claimedPartners, onError = null)
                    return null
                }
                val conversation = db.dao().conversation(message.conversationId)
                if (pauseGate(message.conversationId) || conversation?.paused == true || humanBlocks(message.deduplicationKey, conversation?.step)) {
                    finishDecisionStarted = true
                    withContext(NonCancellable) {
                        db.withTransaction {
                            val dao = db.dao()
                            forGroup { dao.finishOutbox(it, "CANCELLED") }
                        }
                    }
                    return null
                }
                if (deferGate(message.conversationId) || DataMaintenanceLock.isMaintenanceActive) {
                    unclaimStarted = true
                    unclaimGroup(claimedPartners, onError = null)
                    return null
                }
                if (db.dao().outboxMessage(id)?.state != "UNCERTAIN") {
                    return null
                }
                // Uma confirmação cancelada depois da reivindicação (o dono cancelou o horário) não vai no texto.
                partners = claimedPartners.filter { db.dao().outboxMessage(it.id)?.state == "UNCERTAIN" }
                val rawBody = (partners.map { it.body } + message.body).joinToString("\n\n")
                val body = truncateOutboundBody(rawBody)
                bodyOverwritten = body != message.body
                if (bodyOverwritten) db.dao().setClaimedOutboxBody(id, body)
                val sendContext = OutboxSend(id, partners.map { it.id })
                activeSend = sendContext
                withContext(sendContext) {
                    // Aqui dentro: se o cancelamento barrar a entrada, o adaptador não rodou e a linha volta para a fila.
                    enteredAdapter = true
                    adapter.send(message.conversationId, body).also { delivered = it }
                }
            } catch (cancelled: CancellationException) {
                cancelledAfterResult = cancelled
                val sendStarted = activeSend?.sendStarted?.get() == true
                val tracksSendStart = activeSend?.tracksSendStart?.get() == true
                val safeToUnclaimBeforeSend = !finishDecisionStarted &&
                    !unclaimStarted &&
                    delivered == null &&
                    !sendStarted &&
                    (!enteredAdapter || tracksSendStart)
                if (safeToUnclaimBeforeSend) {
                    try {
                        unclaimGroup(partners) { unclaimError ->
                            addSuppressedToSameClassRoot(cancelled, unclaimError)
                        }
                    } catch (_: CancellationException) {
                        // Na saída de withContext(NonCancellable), o stack-trace recovery pode relançar um clone do cancelamento.
                    }
                    throw cancelled
                }
                delivered ?: throw cancelled
            } catch (error: Exception) {
                val sendStarted = activeSend?.sendStarted?.get() == true
                val tracksSendStart = activeSend?.tracksSendStart?.get() == true
                if (!enteredAdapter || (tracksSendStart && !sendStarted && delivered == null)) {
                    // Antes de iniciar o efeito externo, nada saiu: desfaz o claim (salvo cancelamento/unclaim já iniciado) sem mascarar o erro.
                    if (!finishDecisionStarted && !unclaimStarted) {
                        try {
                            unclaimGroup(partners) { cleanupError ->
                                if (cleanupError !== error) error.addSuppressed(cleanupError)
                            }
                        } catch (_: CancellationException) {
                            // Não mascara o erro original se a corrotina cancelar concorrentemente durante o unclaim.
                        }
                    }
                    throw error
                }
                return SendResult.Failed("Resultado incerto; verifique a conversa antes de qualquer novo envio.")
            }
            val quotaBlocked = MessagingSettings.isQuotaUnavailable(result)
            val trayUnreadableUnclaimed = activeSend?.trayUnreadable?.get() == true &&
                !quotaBlocked &&
                !cancelOnUnavailable &&
                activeSend?.sendStarted?.get() != true &&
                result is SendResult.Unavailable
            val attemptsBefore = maxOf(message.attempts, partners.maxOfOrNull { it.attempts } ?: 0)
            val survivingPartners: List<String>? = withContext(NonCancellable) {
                db.withTransaction {
                    val dao = db.dao()
                    val partnerDropped = result is SendResult.Unavailable &&
                        !quotaBlocked &&
                        partners.isNotEmpty() &&
                        dao.outboxMessage(id)?.state == "UNCERTAIN" &&
                        partners.any { dao.outboxMessage(it.id)?.state != "UNCERTAIN" }
                    if (trayUnreadableUnclaimed) {
                        // Bandeja ilegível antes do efeito externo (ex.: piscada de rebind no HyperOS): devolve a
                        // linha para PENDING sem gastar outbox.attempts e sem marcar FAILED.
                        if (bodyOverwritten) dao.setClaimedOutboxBody(id, message.body)
                        dao.unclaimOutbox(id)
                        for (partner in partners) dao.unclaimOutbox(partner.id)
                        null
                    } else if (partnerDropped) {
                        // Só o parceiro deixou de estar reivindicado (ex.: horário cancelado no meio):
                        // nada foi entregue; devolve o aviso sem gastar tentativa e tenta já de novo só com os
                        // parceiros sobreviventes (lista sempre menor, sem laço infinito e sem depender de work.attempt).
                        if (bodyOverwritten) dao.setClaimedOutboxBody(id, message.body)
                        val noticeUnclaimed = dao.unclaimOutboxForRetry(id, 0L) == 1
                        val survived = partners.mapNotNull { partner ->
                            partner.id.takeIf { dao.unclaimOutboxForRetry(it, 0L) == 1 }
                        }
                        if (noticeUnclaimed && survived.size < partners.size) survived else null
                    } else if (retryUnavailable && !quotaBlocked && result is SendResult.Unavailable && attemptsBefore < 2) {
                        val delay = if (attemptsBefore == 0) 1_000L else 5_000L
                        val baseNow = now().coerceAtLeast(0L)
                        val next = if (baseNow > Long.MAX_VALUE - delay) Long.MAX_VALUE else baseNow + delay
                        // Nada foi entregue: o aviso volta com o próprio texto, e a próxima tentativa monta o texto de novo.
                        if (bodyOverwritten) dao.setClaimedOutboxBody(id, message.body)
                        dao.retryOutbox(id, next)
                        for (partner in partners) dao.retryOutbox(partner.id, next)
                        null
                    } else {
                        val terminalState = when {
                            result is SendResult.Sent -> "SENT"
                            result is SendResult.Unavailable && (quotaBlocked || cancelOnUnavailable) -> "CANCELLED"
                            else -> "FAILED"
                        }
                        if (bodyOverwritten && result is SendResult.Unavailable) dao.setClaimedOutboxBody(id, message.body)
                        dao.finishOutbox(id, terminalState)
                        for (partner in partners) dao.finishOutbox(partner.id, terminalState)
                        if (terminalState == "SENT") dao.recordOutboxSentAt(id, now())
                        null
                    }
                }
            }
            cancelledAfterResult?.let { throw it }
            if (survivingPartners != null) {
                remainingConfirmations = survivingPartners
                continue
            }
            return result
        }
    }

    companion object {
        /** Confere se confirmações + aviso unidos por `"\n\n"` cabem no limite seguro de envio ([MAX_OUTBOUND_BODY_LENGTH]). */
        internal fun combinedFitsLimit(confirmationBodies: List<String>, noticeBody: String): Boolean {
            var total = noticeBody.length.toLong()
            for (confirmation in confirmationBodies) {
                total += 2L + confirmation.length.toLong()
                if (total > MAX_OUTBOUND_BODY_LENGTH.toLong()) return false
            }
            return total <= MAX_OUTBOUND_BODY_LENGTH.toLong()
        }
    }
}
