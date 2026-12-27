package com.barberflow.app.conversation

import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.podeTerChegado

/**
 * O cliente pediu o barbeiro e a conversa está em HUMAN (decisão do dono, 18/12/2026).
 *
 * Duas mensagens do robô existem nesse estado, e SÓ elas furam a trava de HUMAN (qualquer outra linha da fila segue barrada):
 * - o aviso do pedido (`handoff:`), uma vez, na hora do pedido;
 * - o lembrete (`wait:`), no máximo a cada 10 minutos e 3 por espera.
 *
 * Pedir o barbeiro logo depois de confirmar um horário (mesmo lote, ou com a confirmação ainda na fila): o horário JÁ está
 * na agenda, então o cliente precisa da confirmação. Ela NÃO sai como uma segunda resposta (o WhatsApp troca ou fecha a
 * notificação logo após a primeira e a segunda se perderia): sai NA MESMA mensagem do aviso, a confirmação, uma linha em
 * branco e o aviso. A linha `handoff:` é a que sai (e a que abre a espera); a(s) `confirm:` terminam junto com ela.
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

    /** Confirmação de um horário já gravado na agenda (marcar, cancelar ou remarcar). */
    fun isBookingConfirmation(deduplicationKey: String?): Boolean =
        deduplicationKey != null && deduplicationKey.startsWith(PersistentConversationCoordinator.CONFIRMATION_DEDUP_PREFIX)

    /** Só o "0" sozinho (como em [menuOptionNumber]: "0️⃣", "0.") devolve ao robô. */
    fun isReturnCommand(body: String): Boolean = menuOptionNumber(body) == 0

    private fun noticeTime(conversationId: String, key: String): Long? {
        val rest = when {
            key.startsWith(HANDOFF_PREFIX) -> key.removePrefix(HANDOFF_PREFIX)
            key.startsWith(WAIT_PREFIX) -> key.removePrefix(WAIT_PREFIX)
            else -> return null
        }
        if (!rest.startsWith("$conversationId:")) return null
        return rest.removePrefix("$conversationId:").substringBefore(':').toLongOrNull()
    }

    /**
     * A mesma chave com a hora trocada por [at]: a hora da chave é a da MENSAGEM QUE SAIU, e um aviso/lembrete que ficou adiado
     * só sai depois (o despachante a regrava na hora em que reivindica a linha); sem isso a janela de 10 min contaria de um
     * momento em que nada foi dito. Devolve null se a chave não é de aviso desta conversa.
     */
    fun rekeyedAt(conversationId: String, key: String, at: Long): String? {
        val prefix = when {
            key.startsWith(HANDOFF_PREFIX) -> HANDOFF_PREFIX
            key.startsWith(WAIT_PREFIX) -> WAIT_PREFIX
            else -> return null
        }
        val rest = key.removePrefix(prefix)
        if (!rest.startsWith("$conversationId:")) return null
        val afterTime = rest.removePrefix("$conversationId:").substringAfter(':', "")
        if (afterTime.isEmpty()) return null
        return "$prefix$conversationId:$at:$afterTime"
    }

    /**
     * A linha saiu, ou pode ter saído: SENT, ou UNCERTAIN (reivindicada e em voo, sem resultado conhecido).
     *
     * CANCELLED com tentativa NÃO conta, e é seguro: nenhuma consulta da fila cancela uma linha `handoff:`/`wait:` que está em
     * voo (as de cancelar só tocam PENDING; só `cancelConfirmationsForAppointment` alcança UNCERTAIN, e ela é só de
     * `confirm:`). Uma dessas linhas só chega a CANCELLED com tentativa gravada pelo próprio despachante, ou ANTES de chamar o
     * adaptador (a trava voltou a fechar depois da reivindicação), ou com `Unavailable`, que por contrato (Messaging.kt)
     * garante nenhum efeito externo (cota, notificação indisponível). Se o envio estourou NO MEIO a linha fica UNCERTAIN, e essa
     * continua contando. Contar a recusada gastava um dos 3 lembretes e calava 10 min por uma mensagem que nunca saiu.
     */
    private fun counts(row: OutboxEntity): Boolean =
        row.state == "PENDING" || row.podeTerChegado

    /**
     * @property carry aviso ou lembrete ainda PENDENTE (adiado por pacing ou notificação trocada): continua valendo, não se
     * cancela nem se conta como enviado, e é ele que sai em vez de um lembrete novo.
     * @property reminderDue já passaram 10 min da última mensagem do robô e o teto de lembretes não foi atingido.
     */
    data class Plan(val carry: OutboxEntity?, val reminderDue: Boolean)

    /** [rows]: linhas `handoff:`/`wait:` da conversa, da mais nova para a mais antiga. */
    fun plan(rows: List<OutboxEntity>, conversationId: String, now: Long): Plan {
        val carry = rows.firstOrNull { it.state == "PENDING" && it.attempts < 3 }
        // Só a espera ATUAL conta (da linha mais nova até o aviso `handoff:` que a abriu, inclusive): uma espera antiga, já
        // encerrada, gravada com o relógio adiantado não pode calar os lembretes da espera nova.
        var lastAt: Long? = null
        var remindersThisWait = 0
        for (row in rows) {
            if (counts(row)) noticeTime(conversationId, row.deduplicationKey)?.let { lastAt = maxOf(lastAt ?: it, it) }
            if (row.deduplicationKey.startsWith(HANDOFF_PREFIX)) break
            if (row.deduplicationKey.startsWith(WAIT_PREFIX) && counts(row)) remindersThisWait++
        }
        // Relógio recuado (última mensagem "no futuro"): na dúvida o robô não fala.
        val windowOpen = lastAt?.let { it >= 0L && now >= it && now - it >= REMINDER_INTERVAL_MS } ?: true
        return Plan(carry, carry == null && windowOpen && remindersThisWait < MAX_REMINDERS_PER_WAIT)
    }
}
