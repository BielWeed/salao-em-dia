package com.barberflow.app.messaging

/**
 * Prazo de uma mensagem para o robô, contado da CHEGADA ao robô e não só do relógio da mensagem.
 * Esperar na fila do próprio robô (pico de mensagens) não pode derrubar quem chegou fresco.
 */
internal object OperationalEventAge {
    /** Mensagem que JÁ chegou ao robô com mais que isso de idade (celular desligado, notificação velha) não é respondida. */
    const val ARRIVAL_LIMIT_MS: Long = 300_000L

    /** Mensagem que chegou fresca pode ser respondida até este tempo depois de enviada. */
    const val ANSWER_LIMIT_MS: Long = 1_800_000L

    /**
     * Fala própria ("Você") continua valendo por 1 hora: é o prazo da pausa da conversa (PAUSE_AUTO_RESUME_MS).
     * Uma fala do dono de 35 min atrás que só aparece agora, junto da mensagem nova do cliente, ainda renova a pausa;
     * com o teto antigo de 30 min o robô voltaria antes de 1 hora da última fala dele.
     */
    const val OWN_OBSERVABLE_MS: Long = 3_600_000L

    /**
     * [receivedAt] é a hora (relógio do robô) em que o robô viu a mensagem pela primeira vez, ou null se não se sabe:
     * sem ela vale a regra antiga de 5 minutos contados de agora. [extraMs] é a folga do ritmo de envio (adaptador).
     * Os dois limites são inclusivos; relógio adiantado e horário inválido são recusados por quem chama.
     */
    fun answerable(timestamp: Long, receivedAt: Long?, now: Long, extraMs: Long = 0L): Boolean {
        val limit = if (receivedAt == null) {
            ARRIVAL_LIMIT_MS
        } else {
            if (receivedAt - timestamp > ARRIVAL_LIMIT_MS) return false
            ANSWER_LIMIT_MS
        }
        return now - timestamp <= limit + extraMs
    }

    /**
     * Fala própria ("Você"): dispensa a regra de chegada de 5 min (se o ouvinte ficou fora e voltou depois, o robô
     * ainda precisa enxergar que o barbeiro já respondeu para não falar por cima). Mantém o teto de 1 hora contado do
     * horário da fala (ver [OWN_OBSERVABLE_MS]); relógio adiantado, `automationSince` e deduplicação ficam com o processador.
     */
    fun observableOwn(timestamp: Long, now: Long): Boolean =
        now - timestamp <= OWN_OBSERVABLE_MS
}
