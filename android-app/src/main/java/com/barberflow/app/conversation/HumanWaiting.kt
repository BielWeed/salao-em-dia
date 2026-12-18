package com.barberflow.app.conversation

import com.barberflow.app.data.OutboxEntity

/**
 * O cliente pediu o barbeiro e a conversa está em HUMAN (decisão do dono, 18/12/2026).
 *
 * Duas mensagens do robô existem nesse estado, e SÓ elas furam a trava de HUMAN (qualquer outra linha da fila segue barrada):
 * - o aviso do pedido (`handoff:`), uma vez, na hora do pedido;
 * - o lembrete (`wait:`), no máximo a cada 10 minutos e 3 por espera.
 *
 * A fila (`outbox`) não tem coluna de hora, e o esquema não muda: a hora vai DENTRO da chave de deduplicação,
 * `handoff:<conversa>:<epochMs>:<evento>` e `wait:<conversa>:<epochMs>:<evento>` (o evento garante chave única no mesmo
 * milissegundo). "Última mensagem do robô" é a maior hora entre essas linhas que contam. Nunca se usa o `updatedAt` da
 * sessão: ele é o relógio do "Pediu há X" da tela Clientes.
 */
object HumanWaiting {
    const val CONFIRMATION =
        "Certo! Já avisei a equipe do salão. Vamos te responder por aqui em breve. Se quiser voltar ao atendimento automático, é só mandar o número 0."
    const val REMINDER = "A equipe do salão já foi avisada e vai te responder em breve. Para voltar ao atendimento automático, mande 0."

    const val REMINDER_INTERVAL_MS = 10 * 60_000L

    /** Teto de lembretes por espera: se o barbeiro respondeu por onde o robô não vê, o robô não insiste para sempre. */
    const val MAX_REMINDERS_PER_WAIT = 3

    internal const val HANDOFF_PREFIX = "handoff:"
    internal const val WAIT_PREFIX = "wait:"

    fun handoffKey(conversationId: String, at: Long, eventKey: String) = "$HANDOFF_PREFIX$conversationId:$at:$eventKey"
    fun waitKey(conversationId: String, at: Long, eventKey: String) = "$WAIT_PREFIX$conversationId:$at:$eventKey"

    /** Linha da fila que pode sair mesmo com a conversa em HUMAN. */
    fun isNotice(deduplicationKey: String?): Boolean =
        deduplicationKey != null && (deduplicationKey.startsWith(HANDOFF_PREFIX) || deduplicationKey.startsWith(WAIT_PREFIX))

    /** Só o "0" sozinho (sem espaços em volta) devolve ao robô. */
    fun isReturnCommand(body: String): Boolean = body.trim() == "0"

    private fun noticeTime(conversationId: String, key: String): Long? {
        val rest = when {
            key.startsWith(HANDOFF_PREFIX) -> key.removePrefix(HANDOFF_PREFIX)
            key.startsWith(WAIT_PREFIX) -> key.removePrefix(WAIT_PREFIX)
            else -> return null
        }
        if (!rest.startsWith("$conversationId:")) return null
        return rest.removePrefix("$conversationId:").substringBefore(':').toLongOrNull()
    }

    /** A linha saiu, ou pode ter saído (a fila marca CANCELLED com tentativa quando o envio estava em voo). */
    private fun counts(row: OutboxEntity): Boolean =
        row.state == "PENDING" || row.state == "UNCERTAIN" || row.state == "SENT" || (row.state == "CANCELLED" && row.attempts > 0)

    /**
     * @property carry aviso ou lembrete ainda PENDENTE (adiado por pacing ou notificação trocada): continua valendo, não se
     * cancela nem se conta como enviado, e é ele que sai em vez de um lembrete novo.
     * @property reminderDue já passaram 10 min da última mensagem do robô e o teto de lembretes não foi atingido.
     */
    data class Plan(val carry: OutboxEntity?, val reminderDue: Boolean)

    /** [rows]: linhas `handoff:`/`wait:` da conversa, da mais nova para a mais antiga. */
    fun plan(rows: List<OutboxEntity>, conversationId: String, now: Long): Plan {
        val carry = rows.firstOrNull { it.state == "PENDING" && it.attempts < 3 }
        val lastAt = rows.filter(::counts).mapNotNull { noticeTime(conversationId, it.deduplicationKey) }.maxOrNull()
        var remindersThisWait = 0
        for (row in rows) {
            if (row.deduplicationKey.startsWith(HANDOFF_PREFIX)) break
            if (row.deduplicationKey.startsWith(WAIT_PREFIX) && counts(row)) remindersThisWait++
        }
        // Relógio recuado (última mensagem "no futuro"): na dúvida o robô não fala.
        val windowOpen = lastAt == null || now - lastAt >= REMINDER_INTERVAL_MS
        return Plan(carry, carry == null && windowOpen && remindersThisWait < MAX_REMINDERS_PER_WAIT)
    }
}
