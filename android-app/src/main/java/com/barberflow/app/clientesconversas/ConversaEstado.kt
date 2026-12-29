package com.barberflow.app.clientesconversas

import com.barberflow.app.contatos.isContactPreBlock
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.ConversationDisplayState
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import com.barberflow.app.messaging.conversationDisplayState
import com.barberflow.app.messaging.isLoopBreakerHumanWait
import com.barberflow.app.messaging.isUnansweredHumanLimitPause
import com.barberflow.app.messaging.pauseExpired
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Ícone com significado fixo na tela Clientes. "Ainda não escreveu" fica sem ícone. */
internal enum class ConversaIcone {
    /** Robô pausado (você respondeu ou corrigiu a conversa). */
    RELOGIO,

    /** Pediu o barbeiro. */
    MAO,

    /** O robô não entendeu. */
    INTERROGACAO,

    /** Duas conversas no mesmo cliente. */
    BALOES,

    /** Bloqueado. */
    PROIBIDO,

    /** Ligado ou completado. */
    VISTO,

    /** Atenção. */
    ALERTA,
}

/** O que acontece com quem estava com você quando o robô geral for ligado de novo. */
internal sealed interface QuandoLigar {
    /** Continua com você: até [ate] (hora de a pausa vencer) ou, sem hora, até você devolver. */
    data class ContinuaComVoce(val ate: Long?) : QuandoLigar

    /** A hora de voltar já passou: ao ligar, o robô responde de novo. */
    object JaVoltaAoRobo : QuandoLigar

    /** A leitura das conversas ainda não entregou a primeira emissão: nada a afirmar nem sugerir erro. */
    object Carregando : QuandoLigar

    /** A leitura das conversas falhou (02d): a pessoa pode ter pedido o barbeiro, e o detalhe diz que não conferiu. */
    object NaoConferido : QuandoLigar

    /** Duas conversas no mesmo cliente: ao ligar, o robô segue sem responder até resolver em Corrigir. */
    object DuasConversas : QuandoLigar

    /** Nada a dizer. */
    object Nada : QuandoLigar
}

/**
 * O estado de uma conversa como a tela Clientes o mostra. Sai da MESMA regra do robô ([conversationDisplayState],
 * [pauseExpired]), só que com a distinção que o dono precisa: quando volta, e por quê.
 */
internal sealed interface ConversaEstado {
    /** O robô responde esta pessoa sozinho (inclui a pausa que já venceu). */
    object RoboResponde : ConversaEstado

    /** Cliente sem conversa ainda (trazido dos contatos ou cadastrado à mão). */
    object AindaNaoEscreveu : ConversaEstado

    /** A leitura das conversas ainda não terminou: há conversa, mas o estado vindo da sessão ainda não chegou. */
    object Carregando : ConversaEstado

    /** A leitura das conversas falhou (02d): há conversa, mas o que o robô faz com ela não foi lido. Nada a afirmar. */
    object NaoConferido : ConversaEstado

    /** Você respondeu no WhatsApp: o robô parou e volta sozinho às [voltaEm] (1 h depois). */
    data class ComVoceRespondeu(val voltaEm: Long) : ConversaEstado

    /** Você ligou ou corrigiu a conversa (`pausedAt = 0`): só volta quando você devolver. */
    object ComVoceCorrigiu : ConversaEstado

    /** Pediu o barbeiro. [voltaEm] nulo: não volta sozinho (D1). Com hora, só quando você já respondeu no WhatsApp. */
    data class PediuBarbeiro(val voltaEm: Long?) : ConversaEstado

    /** O robô não entendeu (anti-laço). [voltaEm] nulo: a pausa não tem hora. */
    data class NaoEntendeu(val voltaEm: Long?) : ConversaEstado

    /** Duas conversas no mesmo cliente: nunca tem hora, resolve-se em Corrigir. */
    object DuasConversas : ConversaEstado

    /** Conversa de verdade bloqueada. */
    object Bloqueado : ConversaEstado

    /** Marcador: bloqueado antes de escrever. */
    object BloqueadoSemEscrever : ConversaEstado

    /** Por cima de tudo menos Bloqueado: o robô geral está desligado. [debaixo] é o que valeria com ele ligado. */
    data class RoboDesligadoParaTodos(val debaixo: ConversaEstado, val quandoLigar: QuandoLigar) : ConversaEstado
}

/**
 * Estado da conversa. [binding] nulo é quem ainda não escreveu. [shared] é `sharedClientIds` (clientes em 2+ conversas).
 * [conversasLidas] falso (02d): só o que vem dos vínculos vale (bloqueado, ainda não escreveu); o resto é [ConversaEstado.NaoConferido].
 * [pedidoVoltaSozinho] é o interruptor da tarefa T-R ([PEDIDO_BARBEIRO_VOLTA_SOZINHO]): ligado, o pedido do barbeiro sem
 * resposta e sem limite passa a voltar 1 h depois do pedido; desligado (hoje), não tem hora.
 */
internal fun estadoDaConversa(
    binding: MessagingBindingEntity?,
    session: ConversationSessionEntity?,
    shared: Set<String>,
    now: Long,
    roboGeralLigado: Boolean,
    pedidoVoltaSozinho: Boolean = PEDIDO_BARBEIRO_VOLTA_SOZINHO,
    conversasLidas: Boolean = true,
    conversasCarregando: Boolean = false,
): ConversaEstado {
    if (binding == null) return ConversaEstado.AindaNaoEscreveu
    val estado = when {
        binding.blocked -> estadoComRoboLigado(binding, session, shared, now, pedidoVoltaSozinho)
        !conversasLidas -> ConversaEstado.NaoConferido
        conversasCarregando -> ConversaEstado.Carregando
        else -> estadoComRoboLigado(binding, session, shared, now, pedidoVoltaSozinho)
    }
    if (roboGeralLigado) return estado
    return when (estado) {
        ConversaEstado.Bloqueado, ConversaEstado.BloqueadoSemEscrever -> estado
        else -> ConversaEstado.RoboDesligadoParaTodos(estado, quandoLigar(estado, binding, session, now))
    }
}

private fun saturatingResumeAt(base: Long): Long =
    if (base > Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS) Long.MAX_VALUE else base + PAUSE_AUTO_RESUME_MS

/** A hora em que a pausa vence, no mesmo critério do [pauseExpired]; nulo quando a pausa não vence sozinha. */
internal fun voltaEmDaPausa(binding: MessagingBindingEntity, session: ConversationSessionEntity?): Long? =
    if (binding.pausedAt > 0 && ((binding.paused && !isUnansweredHumanLimitPause(binding, session)) || isLoopBreakerHumanWait(binding, session))) {
        saturatingResumeAt(binding.pausedAt)
    } else {
        null
    }

private fun estadoComRoboLigado(
    binding: MessagingBindingEntity,
    session: ConversationSessionEntity?,
    shared: Set<String>,
    now: Long,
    pedidoVoltaSozinho: Boolean,
): ConversaEstado {
    val clientId = binding.clientId
    return when (conversationDisplayState(binding, session, shared, now)) {
        ConversationDisplayState.BLOCKED ->
            if (isContactPreBlock(binding)) ConversaEstado.BloqueadoSemEscrever else ConversaEstado.Bloqueado
        ConversationDisplayState.ROBOT_ACTIVE -> ConversaEstado.RoboResponde
        ConversationDisplayState.NEEDS_YOU, ConversationDisplayState.OWNER_TOOK_OVER -> when {
            clientId != null && clientId in shared -> ConversaEstado.DuasConversas
            isLoopBreakerHumanWait(binding, session) ->
                ConversaEstado.NaoEntendeu(voltaEmDaPausa(binding, session))
            session?.step == "HUMAN" -> {
                val pelaPausa = voltaEmDaPausa(binding, session)
                val semResposta = pedidoVoltaSozinho && !binding.paused &&
                    !isUnansweredHumanLimitPause(binding, session) && session.updatedAt > 0
                val peloPedido = if (semResposta) saturatingResumeAt(session.updatedAt) else null
                ConversaEstado.PediuBarbeiro(pelaPausa ?: peloPedido)
            }
            binding.invalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT ->
                ConversaEstado.NaoEntendeu(voltaEmDaPausa(binding, session))
            else -> voltaEmDaPausa(binding, session)?.let { ConversaEstado.ComVoceRespondeu(it) }
                ?: ConversaEstado.ComVoceCorrigiu
        }
    }
}

private fun quandoLigar(
    estado: ConversaEstado,
    binding: MessagingBindingEntity,
    session: ConversationSessionEntity?,
    now: Long,
): QuandoLigar = when (estado) {
    is ConversaEstado.ComVoceRespondeu -> QuandoLigar.ContinuaComVoce(estado.voltaEm)
    ConversaEstado.ComVoceCorrigiu -> QuandoLigar.ContinuaComVoce(null)
    is ConversaEstado.PediuBarbeiro -> QuandoLigar.ContinuaComVoce(estado.voltaEm)
    is ConversaEstado.NaoEntendeu -> QuandoLigar.ContinuaComVoce(estado.voltaEm)
    ConversaEstado.RoboResponde -> if (pauseExpired(binding, now, session)) QuandoLigar.JaVoltaAoRobo else QuandoLigar.Nada
    ConversaEstado.Carregando -> QuandoLigar.Carregando
    ConversaEstado.NaoConferido -> QuandoLigar.NaoConferido
    ConversaEstado.DuasConversas -> QuandoLigar.DuasConversas
    else -> QuandoLigar.Nada
}

/** A chave geral só afeta o detalhe: a linha da lista mostra o mesmo de quando o robô está ligado (telas 01 e 01b). */
internal val ConversaEstado.semChaveGeral: ConversaEstado
    get() = if (this is ConversaEstado.RoboDesligadoParaTodos) debaixo else this

internal val ConversaEstado.icone: ConversaIcone?
    get() = when (this) {
        is ConversaEstado.ComVoceRespondeu, ConversaEstado.ComVoceCorrigiu -> ConversaIcone.RELOGIO
        is ConversaEstado.PediuBarbeiro -> ConversaIcone.MAO
        is ConversaEstado.NaoEntendeu -> ConversaIcone.INTERROGACAO
        ConversaEstado.DuasConversas -> ConversaIcone.BALOES
        ConversaEstado.Bloqueado, ConversaEstado.BloqueadoSemEscrever -> ConversaIcone.PROIBIDO
        ConversaEstado.RoboResponde, ConversaEstado.AindaNaoEscreveu, ConversaEstado.Carregando,
        ConversaEstado.NaoConferido,
        is ConversaEstado.RoboDesligadoParaTodos,
        -> null
    }

/** Entra no filtro Com você (e nas contagens): tudo que está parado esperando o dono. */
internal val ConversaEstado.estaComVoce: Boolean
    get() = when (semChaveGeral) {
        is ConversaEstado.ComVoceRespondeu, ConversaEstado.ComVoceCorrigiu, is ConversaEstado.PediuBarbeiro,
        is ConversaEstado.NaoEntendeu, ConversaEstado.DuasConversas,
        -> true
        else -> false
    }

internal fun horaCurta(epochMs: Long, zone: ZoneId): String =
    DateTimeFormatter.ofPattern("HH:mm").withZone(zone).format(Instant.ofEpochMilli(epochMs))

/** Segunda linha da linha em Com você: o selo ("Você respondeu", "Pediu o barbeiro"...). Nulo fora de Com você. */
internal fun ConversaEstado.seloComVoce(): String? = when (semChaveGeral) {
    is ConversaEstado.PediuBarbeiro -> ClientesTextos.PEDIU_BARBEIRO
    ConversaEstado.DuasConversas -> ClientesTextos.DUAS_CONVERSAS
    ConversaEstado.ComVoceCorrigiu -> ClientesTextos.VOCE_CORRIGIU
    is ConversaEstado.ComVoceRespondeu -> ClientesTextos.VOCE_RESPONDEU
    is ConversaEstado.NaoEntendeu -> ClientesTextos.ROBO_NAO_ENTENDEU
    else -> null
}

/** O selo curto da linha na lista Todos ("Com você · volta 09:58", "Pediu o barbeiro", "Bloqueado"); nulo quando não foge do normal. */
internal fun ConversaEstado.seloTodos(zone: ZoneId): String? = when (val e = semChaveGeral) {
    is ConversaEstado.ComVoceRespondeu -> ClientesTextos.comVoceVolta(horaCurta(e.voltaEm, zone))
    ConversaEstado.ComVoceCorrigiu -> ClientesTextos.COM_VOCE
    ConversaEstado.Bloqueado, ConversaEstado.BloqueadoSemEscrever -> ClientesTextos.BLOQUEADO
    else -> e.seloComVoce()
}

/** A terceira linha em Com você: quando volta (ou por que não volta sozinho). Nulo fora de Com você. */
internal fun ConversaEstado.linhaDeVolta(zone: ZoneId): String? = when (val e = semChaveGeral) {
    is ConversaEstado.ComVoceRespondeu -> ClientesTextos.voltaSozinho(horaCurta(e.voltaEm, zone))
    ConversaEstado.ComVoceCorrigiu -> ClientesTextos.SO_VOLTA_QUANDO_DEVOLVER
    is ConversaEstado.PediuBarbeiro -> e.voltaEm?.let { ClientesTextos.voltaSozinho(horaCurta(it, zone)) }
        ?: ClientesTextos.SO_VOLTA_QUANDO_DEVOLVER
    is ConversaEstado.NaoEntendeu -> e.voltaEm?.let { ClientesTextos.voltaSozinho(horaCurta(it, zone)) }
        ?: ClientesTextos.SO_VOLTA_QUANDO_DEVOLVER
    ConversaEstado.DuasConversas -> ClientesTextos.RESOLVA_EM_CORRIGIR
    else -> null
}

/** "Quando ligar, Bruno continua com você até 09:58" (04e). [nome] é o primeiro nome. Nulo quando não há o que dizer. */
internal fun ConversaEstado.RoboDesligadoParaTodos.linhaQuandoLigar(
    nome: String,
    zone: ZoneId,
    quando: String = ClientesTextos.QUANDO_LIGAR,
): String? =
    when (val q = quandoLigar) {
        is QuandoLigar.ContinuaComVoce ->
            q.ate?.let { ClientesTextos.quandoLigarContinuaAte(nome, horaCurta(it, zone), quando) }
                ?: ClientesTextos.quandoLigarContinuaAteDevolver(nome, quando)
        QuandoLigar.JaVoltaAoRobo -> ClientesTextos.quandoLigarJaVolta(nome, quando)
        QuandoLigar.Carregando -> "Carregando…"
        QuandoLigar.NaoConferido -> ClientesTextos.conversaNaoConferida(nome)
        QuandoLigar.DuasConversas -> ClientesTextos.quandoLigarDuasConversas(nome, quando)
        QuandoLigar.Nada -> null
    }

private fun rankComVoce(estado: ConversaEstado): Int = when (val e = estado.semChaveGeral) {
    is ConversaEstado.PediuBarbeiro -> 0
    is ConversaEstado.ComVoceRespondeu -> 2
    is ConversaEstado.NaoEntendeu -> if (e.voltaEm != null) 2 else 1
    ConversaEstado.ComVoceCorrigiu, ConversaEstado.DuasConversas -> 1
    else -> 3
}

private fun voltaOuMaximo(estado: ConversaEstado): Long = when (val e = estado.semChaveGeral) {
    is ConversaEstado.PediuBarbeiro -> e.voltaEm ?: Long.MAX_VALUE
    is ConversaEstado.ComVoceRespondeu -> e.voltaEm
    is ConversaEstado.NaoEntendeu -> e.voltaEm ?: Long.MAX_VALUE
    else -> Long.MAX_VALUE
}

/**
 * Ordem da lista Com você: Pediu o barbeiro, depois quem não volta sozinho, depois por quem volta mais cedo. Empate fica
 * como veio (a ordenação do Kotlin é estável): o desempate por nome é de quem monta a lista.
 */
internal val ordemComVoce: Comparator<ConversaEstado> =
    compareBy<ConversaEstado> { rankComVoce(it) }.thenBy { voltaOuMaximo(it) }
