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

    /** Mensagem nascida durante uma janela de cegueira pode ser respondida até 60 min depois de enviada. */
    const val BLIND_ANSWER_LIMIT_MS: Long = 3_600_000L

    /** Intervalo mínimo entre gravações de sinal de vida (`lastAliveAt`) em disco. */
    const val HEARTBEAT_MIN_INTERVAL_MS: Long = 60_000L

    /** Janela de cegueira ainda válida em [now] (até 60 min após o robô voltar, ou sob recuo pequeno de relógio até 10 min, mais eventual folga [extraMs]). */
    fun blindWindowActive(blindFrom: Long, blindUntil: Long, now: Long, extraMs: Long = 0L): Boolean =
        blindFrom > 0L &&
            blindUntil > blindFrom &&
            now > 0L &&
            extraMs >= 0L &&
            if (now >= blindUntil) {
                val elapsed = now - blindUntil
                elapsed <= BLIND_ANSWER_LIMIT_MS || elapsed - BLIND_ANSWER_LIMIT_MS <= extraMs
            } else {
                blindUntil - now <= FUTURE_GENERATION_TOLERANCE_MS
            }

    /**
     * Verdadeiro quando a mensagem nasceu no escuro durante `[blindFrom, blindUntil]`:
     * janela ativa em [now], sem linha em `inbound_events` ([seenInDb] == false), `blindFrom <= timestamp <= blindUntil`,
     * e vista pela 1ª vez a partir de `blindUntil` ([receivedAt] nulo = vista agora em [now], ou `receivedAt >= blindUntil`).
     * Numa janela JUNTADA (2ª queda antes de a 1ª vencer) `blindUntil` é a ÚLTIMA reconexão e o robô enxergou entre as duas:
     * [resumedAt] é a PRIMEIRA reconexão, e quem foi visto a partir dela e nunca gravado (a fila em RAM perdeu a vez quando o
     * robô caiu de novo) também nasceu no escuro. Sem [resumedAt] (0, fora de `(0, blindUntil)`) vale `blindUntil`.
     * Quem chama garante que não é fala própria nem mídia.
     */
    fun bornInBlindWindow(
        timestamp: Long,
        receivedAt: Long?,
        now: Long,
        blindFrom: Long,
        blindUntil: Long,
        seenInDb: Boolean = false,
        extraMs: Long = 0L,
        resumedAt: Long = 0L,
    ): Boolean {
        if (seenInDb) return false
        if (!blindWindowActive(blindFrom, blindUntil, now, extraMs)) return false
        if (timestamp < blindFrom || timestamp > blindUntil) return false
        val firstSeen = receivedAt ?: now
        // So vale para quem nasceu ate a 1a reconexao: depois dela o robo estava vivo, e a mensagem recusada ao vivo (velha
        // demais ao chegar) nao volta a ser respondida so porque uma 2a queda juntou as janelas.
        val baseSeenFrom = if (resumedAt in 1 until blindUntil && timestamp <= resumedAt) resumedAt else blindUntil
        // Sob recuo pequeno de relogio (now < blindUntil dentro de FUTURE_GENERATION_TOLERANCE_MS), a 1a leitura da
        // varredura recebe timestamp recuado; afrouxa apenas enquanto now < blindUntil, preservando o contrato H5 quando now >= blindUntil.
        val seenFrom = if (now < blindUntil) {
            minOf(baseSeenFrom, maxOf(blindFrom, blindUntil - FUTURE_GENERATION_TOLERANCE_MS))
        } else {
            baseSeenFrom
        }
        return firstSeen >= seenFrom
    }

    /**
     * [receivedAt] é a hora (relógio do robô) em que o robô viu a mensagem pela primeira vez, ou null se não se sabe:
     * sem ela vale a regra antiga de 5 minutos contados de agora. [extraMs] é a folga do ritmo de envio (adaptador).
     * Quando há janela de cegueira ativa (`blindFrom`/`blindUntil`) e a mensagem nasceu no escuro ([bornInBlindWindow]),
     * o limite passa a [BLIND_ANSWER_LIMIT_MS] + [extraMs].
     * Os limites são inclusivos; relógio adiantado e horário inválido são recusados por quem chama.
     */
    fun answerable(
        timestamp: Long,
        receivedAt: Long?,
        now: Long,
        extraMs: Long = 0L,
        blindFrom: Long = 0L,
        blindUntil: Long = 0L,
        seenInDb: Boolean = false,
    ): Boolean {
        if (timestamp <= 0L || now < timestamp || extraMs < 0L) return false
        val age = now - timestamp
        val regular = run {
            val limit = if (receivedAt == null) {
                ARRIVAL_LIMIT_MS
            } else {
                if (receivedAt > timestamp && receivedAt - timestamp > ARRIVAL_LIMIT_MS) return@run false
                ANSWER_LIMIT_MS
            }
            age <= limit || age - limit <= extraMs
        }
        if (regular) return true
        return bornInBlindWindow(timestamp, receivedAt, now, blindFrom, blindUntil, seenInDb, extraMs) &&
            (age <= BLIND_ANSWER_LIMIT_MS || age - BLIND_ANSWER_LIMIT_MS <= extraMs)
    }

    /**
     * Fala própria ("Você"): dispensa a regra de chegada de 5 min (se o ouvinte ficou fora e voltou depois, o robô
     * ainda precisa enxergar que o barbeiro já respondeu para não falar por cima). Mantém o teto de 1 hora contado do
     * horário da fala (ver [OWN_OBSERVABLE_MS]); relógio adiantado, `automationSince` e deduplicação ficam com o processador.
     */
    fun observableOwn(timestamp: Long, now: Long): Boolean =
        timestamp > 0L && now >= timestamp && now - timestamp <= OWN_OBSERVABLE_MS
}
