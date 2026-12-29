package com.barberflow.app.messaging

import android.os.RemoteException
import android.os.UserHandle
import android.content.Context
import android.service.notification.StatusBarNotification
import com.barberflow.app.conversation.OutboxSend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext

/** Never retains a PendingIntent. Every effect resolves and validates the live notification again. */
class OperationalAndroidAdapter(
    context: Context,
    private val expected: OperationalBatch,
    private val notificationKey: String,
    private val currentNotification: () -> StatusBarNotification?,
    private val profileSerial: (UserHandle) -> Long,
    private val authorized: suspend () -> Boolean,
    private val deliver: suspend (() -> SendResult) -> SendResult,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxEventAgeMs: () -> Long = { MAX_EVENT_AGE_MS },
    private val eventReceivedAt: Map<String, Long> = emptyMap(),
    private val blindFrom: Long = 0L,
    private val blindUntil: Long = 0L,
    private val onTrayUnreadable: () -> Unit = {},
    private val blindResumedAt: Long = 0L,
    private val persistedRetryEventKeys: Set<String> = emptySet(),
) : MessagingAdapter {
    private val applicationContext = context.applicationContext
    override suspend fun send(conversationId: String, body: String): SendResult {
        val outboxSend = currentCoroutineContext()[OutboxSend]
        outboxSend?.tracksSendStart?.set(true)
        if (conversationId != expected.identityHash || !authorized()) return SendResult.Unavailable("Automação pausada")
        val customerEvents = expected.events.filter { !it.own }
        if (customerEvents.isEmpty()) return SendResult.Unavailable("Evento indisponível")
        val instant = now()
        val extraMs = maxEventAgeMs().coerceIn(MAX_EVENT_AGE_MS, MAX_EVENT_AGE_MS + MAX_PACING_EXTENSION_MS) - MAX_EVENT_AGE_MS
        val blindActive = OperationalEventAge.blindWindowActive(blindFrom, blindUntil, instant, extraMs)
        // Prazo contado da chegada ao robô (30 min se chegou fresca; 60 min se nasceu no escuro); sem hora de chegada vale 5 min.
        // O processador já gravou a resposta de uma mensagem que valia; uma mensagem posterior editada ou atrasada, fora do
        // prazo, não pode derrubar essa resposta. Basta uma do cliente valer; relógio adiantado ou inválido recusa.
        if (instant <= 0L ||
            expected.events.any { it.timestamp <= 0L || it.timestamp > instant } ||
            customerEvents.none {
                val useBlind = !it.media && blindActive
                val receivedAt = eventReceivedAt[it.eventKey]
                OperationalEventAge.answerable(
                    timestamp = it.timestamp,
                    receivedAt = receivedAt,
                    now = instant,
                    extraMs = extraMs,
                    blindFrom = if (useBlind) blindFrom else 0L,
                    blindUntil = if (useBlind) blindUntil else 0L,
                ) || (
                    // Resposta já decidida numa varredura da janela que juntou com quedas seguintes: a chegada gravada
                    // ficou antes do novo blindUntil. Mesma condição do processador (que só deixa passar linha PENDING),
                    // exigindo janela ativa válida; respeita blindResumedAt para mensagens ainda não persistidas em PENDING,
                    // enquanto persistedRetryEventKeys preserva retries legítimos já gravados em outbox (ex.: 3 quedas).
                    useBlind && receivedAt != null &&
                        it.timestamp in blindFrom..blindUntil &&
                        (
                            if (blindResumedAt > 0L && it.eventKey !in persistedRetryEventKeys) {
                                blindResumedAt < blindUntil &&
                                    it.timestamp <= blindResumedAt &&
                                    receivedAt >= blindResumedAt
                            } else {
                                receivedAt >= blindFrom
                            }
                        ) &&
                        run {
                            val age = instant - it.timestamp
                            age <= OperationalEventAge.BLIND_ANSWER_LIMIT_MS ||
                                age - OperationalEventAge.BLIND_ANSWER_LIMIT_MS <= extraMs
                        }
                    )
            }
        ) return SendResult.Unavailable("Evento fora do prazo")
        val current = try {
            currentNotification() ?: return SendResult.Unavailable("Notificação indisponível")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            // Listener momentarily unbound (HyperOS rebind): mark unreadable so outbox unclaims without burning attempts.
            outboxSend?.trayUnreadable?.set(true)
            onTrayUnreadable()
            return SendResult.Unavailable("Notificação indisponível")
        } catch (_: RemoteException) {
            outboxSend?.trayUnreadable?.set(true)
            onTrayUnreadable()
            return SendResult.Unavailable("Notificação indisponível")
        } catch (_: RuntimeException) {
            // Structural (counts toward the failure pause): a reader crash repeats on every message.
            return SendResult.Unavailable("Falha ao ler a notificação")
        }
        val action = try {
            if (current.key != notificationKey) return SendResult.Unavailable("Notificação substituída")
            val serial = profileSerial(current.user)
            if (serial < 0L) {
                outboxSend?.trayUnreadable?.set(true)
                onTrayUnreadable()
                return SendResult.Unavailable("Notificação indisponível")
            }
            val batch = OperationalNotificationParser.parse(current.packageName, serial, current.notification)
                ?: return SendResult.Unavailable("Notificação sem identidade verificável")
            if (batch.identityHash != expected.identityHash || batch.events != expected.events) return SendResult.Unavailable("Notificação atualizada")
            when (val outcome = OperationalNotificationParser.replyActionOutcome(current.packageName, serial, current.notification, profileSerial)) {
                is OperationalReplyActionOutcome.Found -> outcome.action to outcome.remoteInput
                OperationalReplyActionOutcome.TransientIpcFailure -> {
                    outboxSend?.trayUnreadable?.set(true)
                    onTrayUnreadable()
                    return SendResult.Unavailable("Notificação indisponível")
                }
                OperationalReplyActionOutcome.Missing ->
                    return SendResult.Unavailable("Sem ação de resposta compatível")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            // Listener momentarily unbound (HyperOS rebind): a race, never a device failure.
            outboxSend?.trayUnreadable?.set(true)
            onTrayUnreadable()
            return SendResult.Unavailable("Notificação indisponível")
        } catch (_: RemoteException) {
            outboxSend?.trayUnreadable?.set(true)
            onTrayUnreadable()
            return SendResult.Unavailable("Notificação indisponível")
        } catch (_: RuntimeException) {
            // Structural (counts toward the failure pause): a parse/replyAction crash repeats on every message.
            return SendResult.Unavailable("Falha ao ler a notificação")
        }
        if (!authorized()) return SendResult.Unavailable("Automação pausada")
        val result = deliver {
            outboxSend?.sendStarted?.set(true)
            NotificationParser.reply(applicationContext, action.first, action.second, body)
        }
        // Diário: atraso entre a mensagem mais nova do cliente e a entrega da resposta. Medir nunca muda o resultado.
        val newest = customerEvents.maxOf { it.timestamp }
        if (result == SendResult.Sent && newest > 0L) RobotDiary(applicationContext, now).recordReply(now() - newest)
        return result
    }

    companion object {
        const val MAX_EVENT_AGE_MS: Long = 300_000L
        internal const val MAX_PACING_EXTENSION_MS: Long = ReplyPacing.MAX_DELAY_MS * 2 + 2_000L
    }
}
