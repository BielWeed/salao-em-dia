package com.barberflow.app.clientesconversas

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalPendingNotificationNavigation
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.formatShortDayMonth
import com.barberflow.app.barbearia.hasSearchTextLetter
import com.barberflow.app.barbearia.sortClientsForDisplay
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.contactNameKey120
import com.barberflow.app.contatos.decodeOrigem
import com.barberflow.app.contatos.isContactPreBlock
import com.barberflow.app.contatos.isMatchableLabel
import com.barberflow.app.conversas.BLOCK_CONFIRMATION_MESSAGE
import com.barberflow.app.conversas.blockConfirmationTitle
import com.barberflow.app.conversas.separateConfirmationMessage
import com.barberflow.app.conversas.separateConfirmationTitle
import com.barberflow.app.conversas.safeContactName
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.CLIENT_LINKED_ELSEWHERE_MESSAGE
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.ReturnToRobotResult
import com.barberflow.app.messaging.sharedClientIds
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.canDismissClientesSheet
import com.barberflow.app.screens.clientesNowEpochMs
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.FolhaSemVoltarProprio
import com.barberflow.app.ui.VoltarDaFolha
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.maiorPalavraPx
import com.barberflow.app.ui.rememberFechamentoDaFolha
import com.barberflow.app.ui.runInsideOverlay
import com.barberflow.app.ui.topoLivreDaFolha
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.updateScreenAfterSave
import com.barberflow.app.ui.theme.BarberColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

// =====================================================================================================================
// O QUE A FOLHA MOSTRA (lógica pura: o que cada pessoa oferece e diz)
// =====================================================================================================================

/** A bolinha do status quando não há ícone: verde (o robô responde), clara (ainda não escreveu), escura (robô desligado). */
internal enum class PontoStatus { VERDE, CLARO, ESCURO }

/** A seção "ROBÔ PARA ESTA PESSOA": ícone (ou bolinha), título, explicação e, com o robô geral desligado, quando volta. */
internal data class StatusDetalhe(
    val icone: ConversaIcone?,
    val ponto: PontoStatus?,
    val titulo: String,
    val texto: String,
    /** "Quando ligar, Bruno continua com você até 09:58" (04e); nulo quando não há o que dizer. */
    val quandoLigar: String?,
    val carregando: Boolean = false,
)

/** O bloco "NO WHATSAPP" no pé da folha. */
internal sealed interface BlocoWhatsApp {
    /** Uma linha por conversa de verdade: "Aparece como “X”" e Corrigir (06, 06a). */
    data class Conversas(val itens: List<Item>) : BlocoWhatsApp

    data class Item(val id: String, val nomeNoWhatsApp: String, val bloqueada: Boolean)

    /** Quem nunca escreveu: "Nome no app" × "Nome no WhatsApp" (04c). [nomeNoWhatsApp] nulo: o app não sabe o nome. */
    data class LadoALado(val nomeNoApp: String, val nomeNoWhatsApp: String?, val dica: String) : BlocoWhatsApp

    /** Não é cliente (06, 06c) ou cadastro à mão sem conversa (D9): sem bloco. */
    object Nenhum : BlocoWhatsApp
}

/**
 * "Bloquear antes de escrever" (04c): bloqueia pelo NOME que o WhatsApp mostra. [repetido]: outra pessoa tem o mesmo nome (ou o
 * app não sabe o nome), então bloquear pegaria quem não devia: o botão fica desligado, com a dica.
 */
internal data class BloquearAntes(val clientId: String, val nomeNoWhatsApp: String, val repetido: Boolean)

/** Tudo que a folha de detalhe precisa para desenhar e agir. Sai de [montarDetalhe]; não lê banco nem relógio. */
internal data class ClienteDetalheModelo(
    val clientId: String?,
    val nome: String,
    /** As linhas cinzas abaixo do nome: "(34) 99702-3344 · Cadastrado por você" e "Última visita 3 dez". */
    val subtitulos: List<String>,
    /** Só quem é cliente tem Editar. */
    val podeEditar: Boolean,
    val status: StatusDetalhe,
    /** A conversa que o botão "Devolver ao robô" devolve; nulo: sem o botão. */
    val devolverConversaId: String?,
    /** As conversas ATIVAS que o botão Bloquear bloqueia (a pessoa com duas é bloqueada nas duas); vazio: sem o botão. */
    val bloquearConversaIds: List<String>,
    /** As linhas bloqueadas (conversa ou marcador) que o botão Desbloquear solta; vazio: sem o botão. */
    val desbloquearConversaIds: List<String>,
    /** Desbloquear uma conversa de quem TEM outra ativa faz o robô parar na ativa: pede confirmação antes. */
    val desbloquearPedeConfirmacao: Boolean,
    val bloquearAntes: BloquearAntes?,
    /** "É um cliente que já tenho": a conversa de quem escreveu e não é cliente. */
    val jaTenhoConversaId: String?,
    val dicaSemConversa: String?,
    val whatsapp: BlocoWhatsApp,
)

/** Os clientes que "É outro cliente" e "É um cliente que já tenho" oferecem: todos, menos o provisório do robô que tem conversa. */
internal fun candidatosDeCliente(clients: List<ClientEntity>, bindings: List<MessagingBindingEntity>): List<ClientEntity> {
    val comConversa = bindings.mapNotNullTo(HashSet()) { it.clientId }
    return sortClientsForDisplay(clients.filterNot { it.ehProvisorioDoRoboComConversa(comConversa) })
}

/**
 * O nome curto usado dentro de frases ("Quando ligar, Bruno…", "a conversa de Bruno agora"). Com nome de pessoa, é só o
 * primeiro nome; quando não há nenhuma letra (telefone como "+55 34 99877-1203"), usa o nome inteiro para não cortar em "+55".
 */
internal fun primeiroNomeDe(nome: String): String {
    val limpo = nome.trim()
    return if (hasSearchTextLetter(limpo)) limpo.substringBefore(' ') else limpo
}

/**
 * O detalhe de UMA pessoa (a [linha] da lista) com o que o banco tem agora. As conversas dela são as de [ClienteLinhaModelo.
 * conversationIds]; o estado de cada uma sai da MESMA regra da lista ([estadoDaConversa]) e, entre as ativas, a que mais
 * precisa do dono manda no texto e no botão Devolver. [robo] só muda o texto do status (04e), nunca os botões.
 */
internal fun montarDetalhe(
    linha: ClienteLinhaModelo,
    clients: List<ClientEntity>,
    bindings: List<MessagingBindingEntity>,
    sessions: List<ConversationSessionEntity>,
    appointments: List<AppointmentEntity>,
    now: Long,
    zone: ZoneId,
    robo: RoboAgora,
    conversasLidas: Boolean = true,
    conversasCarregando: Boolean = false,
    appointmentsLoaded: Boolean = true,
    storeZoneLoaded: Boolean = true,
): ClienteDetalheModelo {
    // Com um passo faltando ele também não responde nem volta sozinho para ninguém: o mesmo desenho do desligado (04e), com outro título.
    val roboGeralLigado = robo == RoboAgora.RESPONDE || robo == RoboAgora.CONFERINDO
    val cliente = linha.clientId?.let { id -> clients.firstOrNull { it.id == id } }
    val porId = bindings.associateBy { it.conversationId }
    val sessaoPorId = sessions.associateBy { it.conversationId }
    val compartilhados = sharedClientIds(bindings)
    val minhas = linha.conversationIds.mapNotNull { porId[it] }
    val ativas = minhas.filter { !it.blocked }
    val bloqueadas = minhas.filter { it.blocked }
    val estados = minhas.associate {
        it.conversationId to estadoDaConversa(
            it,
            sessaoPorId[it.conversationId],
            compartilhados,
            now,
            roboGeralLigado,
            conversasLidas = conversasLidas,
            conversasCarregando = conversasCarregando,
        )
    }

    // A conversa que manda: entre as ativas, quem mais precisa do dono (a ordem da lista Com você); sem ninguém parado, a primeira.
    val escolhida: MessagingBindingEntity? = ativas
        .filter { estados.getValue(it.conversationId).estaComVoce }
        .minWithOrNull(Comparator { a, b -> ordemComVoce.compare(estados.getValue(a.conversationId), estados.getValue(b.conversationId)) })
        ?: ativas.firstOrNull()
    val estado: ConversaEstado = when {
        minhas.isEmpty() -> ConversaEstado.AindaNaoEscreveu
        escolhida != null -> estados.getValue(escolhida.conversationId)
        bloqueadas.all { isContactPreBlock(it) } -> ConversaEstado.BloqueadoSemEscrever
        else -> ConversaEstado.Bloqueado
    }
    val logica = estado.semChaveGeral
    val naoECliente = cliente == null
    val nome = linha.nome
    val primeiroNome = primeiroNomeDe(nome)

    val devolver = when (logica) {
        is ConversaEstado.ComVoceRespondeu, ConversaEstado.ComVoceCorrigiu, is ConversaEstado.PediuBarbeiro,
        is ConversaEstado.NaoEntendeu,
        -> escolhida?.conversationId
        else -> null
    }
    val reaisAtivas = ativas.filter { !isContactPreBlock(it) }
    val origem = cliente?.let { decodeOrigem(it.source) }
    val semConversa = minhas.isEmpty()
    val marcador = minhas.firstOrNull { isContactPreBlock(it) }

    val bloquearAntes = if (cliente != null && semConversa && origem is OrigemCliente.Contatos) {
        val nomeWa = origem.nomeNoWhatsApp
        BloquearAntes(cliente.id, nomeWa.orEmpty(), repetido = nomeRepetido(nomeWa, cliente.id, clients, bindings))
    } else {
        null
    }

    val whatsapp: BlocoWhatsApp = when {
        cliente == null -> BlocoWhatsApp.Nenhum
        minhas.any { !isContactPreBlock(it) } -> BlocoWhatsApp.Conversas(
            minhas.filter { !isContactPreBlock(it) }
                .map { BlocoWhatsApp.Item(it.conversationId, safeContactName(it, cliente), it.blocked) },
        )
        semConversa && origem is OrigemCliente.Contatos ->
            BlocoWhatsApp.LadoALado(cliente.name, origem.nomeNoWhatsApp, ClientesTextos.RECONHECE_PELO_NOME)
        marcador != null -> BlocoWhatsApp.LadoALado(cliente.name, marcador.displayLabel.ifBlank { null }, ClientesTextos.RECONHECE_PELO_NOME)
        else -> BlocoWhatsApp.Nenhum
    }

    return ClienteDetalheModelo(
        clientId = cliente?.id,
        nome = nome,
        subtitulos = subtitulos(
            cliente = cliente,
            minhas = minhas,
            estado = logica,
            appointments = appointments,
            now = now,
            zone = zone,
            appointmentsLoaded = appointmentsLoaded,
            storeZoneLoaded = storeZoneLoaded,
        ),
        podeEditar = cliente != null,
        status = status(
            estado = estado,
            naoECliente = naoECliente,
            primeiroNome = primeiroNome,
            zone = zone,
            robo = robo,
            bloqueadasReais = bloqueadas.count { !isContactPreBlock(it) },
            storeZoneLoaded = storeZoneLoaded,
        ),
        devolverConversaId = devolver,
        bloquearConversaIds = conversasParaBloquear(linha, bindings),
        desbloquearConversaIds = bloqueadas.map { it.conversationId },
        desbloquearPedeConfirmacao = bloqueadas.any { !isContactPreBlock(it) } && ativas.any { !isContactPreBlock(it) },
        bloquearAntes = bloquearAntes,
        jaTenhoConversaId = if (naoECliente) reaisAtivas.firstOrNull()?.conversationId else null,
        dicaSemConversa = if (cliente != null && semConversa && origem !is OrigemCliente.Contatos) ClientesTextos.DICA_SEM_CONVERSA else null,
        whatsapp = whatsapp,
    )
}

/** As conversas que Bloquear atinge: as ATIVAS desta pessoa. É a mesma conta na ficha e na página Pessoas sem cadastro. */
internal fun conversasParaBloquear(linha: ClienteLinhaModelo, bindings: List<MessagingBindingEntity>): List<String> {
    val porId = bindings.associateBy { it.conversationId }
    return linha.conversationIds.filter { porId[it]?.blocked == false }
}

/** Outra pessoa (cliente trazido dos contatos ou conversa) já tem esse nome no WhatsApp, ou o app não sabe o nome: não dá para bloquear por nome. */
private fun nomeRepetido(
    nomeWhatsApp: String?,
    clientId: String,
    clients: List<ClientEntity>,
    bindings: List<MessagingBindingEntity>,
): Boolean {
    if (nomeWhatsApp == null || !isMatchableLabel(nomeWhatsApp)) return true
    val chave = contactNameKey120(nomeWhatsApp)
    val outroCliente = clients.any { outro ->
        outro.id != clientId && (decodeOrigem(outro.source) as? OrigemCliente.Contatos)
            ?.let { o -> listOfNotNull(o.nomeNoWhatsApp, o.apelido).any { contactNameKey120(it) == chave } } == true
    }
    val outraConversa = bindings.any { it.clientId != clientId && contactNameKey120(it.displayLabel) == chave }
    return outroCliente || outraConversa
}

private fun quandoEscreveuSemFuso(epochMs: Long, now: Long): String {
    if (epochMs <= 0L) return "antes"
    if (now <= epochMs) return "agora"
    val diff = now - epochMs
    if (diff < 60_000L) return "agora"
    if (diff < 3_600_000L) return "há ${diff / 60_000L} min"
    return "antes"
}

private fun subtitulos(
    cliente: ClientEntity?,
    minhas: List<MessagingBindingEntity>,
    estado: ConversaEstado,
    appointments: List<AppointmentEntity>,
    now: Long,
    zone: ZoneId,
    appointmentsLoaded: Boolean,
    storeZoneLoaded: Boolean,
): List<String> {
    if (cliente == null) {
        val real = minhas.firstOrNull { !isContactPreBlock(it) }
            ?: return listOf(ClientesTextos.ORIGEM_CONTATOS)
        // Em Com você o desenho diz a hora ("às 08:40"); fora dele (ou sem hora válida), quanto tempo faz ("há 5 min" / "antes").
        val quando = if (!storeZoneLoaded) {
            quandoEscreveuSemFuso(real.lastSeenAt, now)
        } else if (estado.estaComVoce && real.lastSeenAt > 0L) {
            "às ${horaCurta(real.lastSeenAt, zone)}"
        } else {
            quandoEscreveu(real.lastSeenAt, now, zone)
        }
        return listOf(ClientesTextos.semCadastro(ClientesTextos.escreveu(quando)))
    }
    val origem = when (decodeOrigem(cliente.source)) {
        OrigemCliente.Manual -> ClientesTextos.ORIGEM_MANUAL
        OrigemCliente.Robo -> ClientesTextos.ORIGEM_ROBO
        is OrigemCliente.Contatos -> ClientesTextos.ORIGEM_CONTATOS
    }
    val primeira = listOf(formatPhone(cliente.phone), origem).filter { it.isNotEmpty() }.joinToString(" · ")
    val segunda = if (!appointmentsLoaded) {
        "Carregando…"
    } else {
        val ultimaVisita = appointments
            .filter { it.clientId == cliente.id && it.status == "CONFIRMED" && it.startsAtEpochMs < now }
            .maxOfOrNull { it.startsAtEpochMs }
        when {
            ultimaVisita == null -> ClientesTextos.AINDA_NAO_VEIO
            !storeZoneLoaded -> "Carregando…"
            else -> {
                val anoHoje = Instant.ofEpochMilli(now).atZone(zone).year
                ClientesTextos.ultimaVisita(formatShortDayMonth(Instant.ofEpochMilli(ultimaVisita).atZone(zone).toLocalDate(), anoHoje))
            }
        }
    }
    return listOf(primeira, segunda)
}

private fun status(
    estado: ConversaEstado,
    naoECliente: Boolean,
    primeiroNome: String,
    zone: ZoneId,
    robo: RoboAgora,
    bloqueadasReais: Int,
    storeZoneLoaded: Boolean,
): StatusDetalhe {
    val faltaPasso = robo == RoboAgora.FALTA_PASSO
    if (estado is ConversaEstado.RoboDesligadoParaTodos) {
        // Pedido ainda sem resposta (sem hora de volta): é a pessoa esperando, com o robô parado ou não.
        val aguardandoFuso = !storeZoneLoaded &&
            estado.quandoLigar is QuandoLigar.ContinuaComVoce &&
            estado.quandoLigar.ate != null
        val quandoLigar = when {
            estado.debaixo is ConversaEstado.PediuBarbeiro && estado.debaixo.voltaEm == null ->
                ClientesTextos.quandoLigarPediuBarbeiro(primeiroNome)
            aguardandoFuso -> "Carregando…"
            else -> estado.linhaQuandoLigar(primeiroNome, zone, if (faltaPasso) ClientesTextos.QUANDO_VOLTAR else ClientesTextos.QUANDO_LIGAR)
        }
        return StatusDetalhe(
            icone = null,
            ponto = PontoStatus.ESCURO,
            titulo = if (faltaPasso) ClientesTextos.STATUS_PARADO_TITULO else ClientesTextos.ROBO_DESLIGADO,
            texto = if (faltaPasso) ClientesTextos.STATUS_PARADO_TEXTO else ClientesTextos.STATUS_DESLIGADO_TEXTO,
            quandoLigar = quandoLigar,
            carregando = aguardandoFuso,
        )
    }
    return when (estado) {
        is ConversaEstado.ComVoceRespondeu -> if (!storeZoneLoaded) {
            StatusDetalhe(
                ConversaIcone.RELOGIO, null, ClientesTextos.STATUS_COM_VOCE_TITULO,
                if (naoECliente) {
                    "Você respondeu no WhatsApp. Carregando o horário de volta…"
                } else {
                    "Você respondeu no WhatsApp, então o robô parou. Carregando o horário de volta…"
                },
                null,
                carregando = true,
            )
        } else {
            StatusDetalhe(
                ConversaIcone.RELOGIO, null, ClientesTextos.STATUS_COM_VOCE_TITULO,
                horaCurta(estado.voltaEm, zone).let {
                    if (naoECliente) ClientesTextos.statusComVoceNaoClienteTexto(it) else ClientesTextos.statusComVoceTexto(it)
                },
                null,
            )
        }
        ConversaEstado.ComVoceCorrigiu ->
            StatusDetalhe(ConversaIcone.RELOGIO, null, ClientesTextos.STATUS_COM_VOCE_TITULO, ClientesTextos.STATUS_COM_VOCE_SEM_PRAZO_TEXTO, null)
        is ConversaEstado.PediuBarbeiro -> if (estado.voltaEm != null && !storeZoneLoaded) {
            StatusDetalhe(
                ConversaIcone.MAO, null, ClientesTextos.STATUS_PEDIU_TITULO,
                "Você respondeu no WhatsApp, então o robô parou. Carregando o horário de volta…",
                null,
                carregando = true,
            )
        } else {
            StatusDetalhe(
                ConversaIcone.MAO, null, ClientesTextos.STATUS_PEDIU_TITULO,
                ClientesTextos.statusPediuTexto(estado.voltaEm?.let { horaCurta(it, zone) }), null,
            )
        }
        is ConversaEstado.NaoEntendeu -> if (estado.voltaEm != null && !storeZoneLoaded) {
            StatusDetalhe(
                ConversaIcone.INTERROGACAO, null, ClientesTextos.ROBO_NAO_ENTENDEU,
                "O robô não entendeu as últimas mensagens e parou. Carregando o horário de volta…",
                null,
                carregando = true,
            )
        } else {
            StatusDetalhe(
                ConversaIcone.INTERROGACAO, null, ClientesTextos.ROBO_NAO_ENTENDEU,
                ClientesTextos.statusNaoEntendeuTexto(estado.voltaEm?.let { horaCurta(it, zone) }), null,
            )
        }
        ConversaEstado.DuasConversas ->
            StatusDetalhe(ConversaIcone.BALOES, null, ClientesTextos.DUAS_CONVERSAS, ClientesTextos.STATUS_DUAS_TEXTO, null)
        ConversaEstado.Bloqueado, ConversaEstado.BloqueadoSemEscrever ->
            StatusDetalhe(
                ConversaIcone.PROIBIDO, null, ClientesTextos.STATUS_BLOQUEADO_TITULO,
                ClientesTextos.statusBloqueadoTexto(bloqueadasReais, roboParado = faltaPasso || robo == RoboAgora.DESLIGADO), null,
            )
        ConversaEstado.AindaNaoEscreveu ->
            StatusDetalhe(
                null, PontoStatus.CLARO, ClientesTextos.STATUS_AINDA_NAO_TITULO,
                if (faltaPasso || robo == RoboAgora.DESLIGADO) ClientesTextos.STATUS_AINDA_NAO_PARADO_TEXTO else ClientesTextos.STATUS_AINDA_NAO_TEXTO,
                null,
            )
        ConversaEstado.Carregando -> StatusDetalhe(
            null, PontoStatus.CLARO, "Carregando…", "Conferindo a conversa no aparelho.", null,
            carregando = true,
        )
        ConversaEstado.NaoConferido -> StatusDetalhe(
            null, PontoStatus.CLARO, ClientesTextos.STATUS_NAO_CONFERIDO_TITULO, ClientesTextos.STATUS_NAO_CONFERIDO_TEXTO, null,
        )
        // Parado ou desligado já saiu acima. Aqui ele responde, ou o app ainda não sabe.
        ConversaEstado.RoboResponde -> if (robo == RoboAgora.CONFERINDO) {
            StatusDetalhe(null, PontoStatus.CLARO, ClientesTextos.STATUS_CONFERINDO_TITULO, ClientesTextos.STATUS_CONFERINDO_TEXTO, null)
        } else {
            StatusDetalhe(
                null, PontoStatus.VERDE, ClientesTextos.STATUS_RESPONDE_TITULO,
                if (naoECliente) ClientesTextos.STATUS_RESPONDE_NOVO_TEXTO else ClientesTextos.STATUS_RESPONDE_TEXTO, null,
            )
        }
        is ConversaEstado.RoboDesligadoParaTodos -> error("tratado acima")
    }
}

// =====================================================================================================================
// A FOLHA (telas 04 a 06c)
// =====================================================================================================================

private enum class Etapa { DETALHE, CORRIGIR, ESCOLHER }

private enum class Estilo { SUAVE, PERIGO, NEUTRO, DESLIGADO }

/**
 * A folha de detalhe de uma pessoa (04, 04b a 04f, 06, 06a, 06c). Uma folha só: Corrigir e "É outro cliente" trocam o
 * conteúdo dela (06b) em vez de abrir outra por cima. Quem a monta (a tela Clientes) entrega o [detalhe] já pronto e as
 * ações; depois de qualquer ação que dá certo ela se fecha ([onFechar]) e o texto de resultado vai para o topo da tela (no
 * bloqueio o resultado é a faixa Desfazer da tela, e o topo fica sem texto).
 *
 * Quem grava é o [acoes] (as funções de dados do T3) e o [bindings] (devolver, separar, trocar): a folha não escreve SQL.
 * [onBloqueou] recebe o aviso "Bruno Lima bloqueado." e as fotos para o Desfazer; a faixa é da tela, não da folha.
 * [onBloquearAntes] é o gancho do bloqueio de quem nunca escreveu: sem ele o botão não aparece (hoje a tela Clientes não o
 * liga), e esta folha NUNCA cria o marcador por conta própria.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ClienteDetalheSheet(
    detalhe: ClienteDetalheModelo,
    candidatos: List<ClientEntity>,
    acoes: ClientesAcoes,
    bindings: ConversationBindings,
    host: ScreenHost,
    onFechar: () -> Unit,
    onEditar: () -> Unit,
    onBloqueou: (aviso: String, fotos: List<FotoBloqueio>) -> Unit,
    onBloquearAntes: ((clientId: String, nomeNoWhatsApp: String) -> Unit)? = null,
    dadosCarregados: Boolean = true,
    sessoesCarregadas: Boolean = true,
    onErroMudou: (String?) -> Unit = {},
) {
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val ocupadoAgora by rememberUpdatedState(host.busy)
    val dadosCarregadosAgora by rememberUpdatedState(dadosCarregados)
    val sessoesCarregadasAgora by rememberUpdatedState(sessoesCarregadas)
    val acoesBloqueadas = host.busy || executionState?.busy == true || !dadosCarregados
    val devolverBloqueado = acoesBloqueadas || !sessoesCarregadas
    val onErroMudouAgora by rememberUpdatedState(onErroMudou)
    val sheetMounted = remember { AtomicBoolean(true) }
    DisposableEffect(sheetMounted) {
        sheetMounted.set(true)
        onDispose { sheetMounted.set(false) }
    }
    fun isBusyNow(): Boolean = ocupadoAgora || currentExecutionState?.busy == true || currentExecutionState?.inFlight?.get() == true
    fun isAcoesBloqueadasAgora(): Boolean = isBusyNow() || !dadosCarregadosAgora
    fun isDevolverBloqueadoAgora(): Boolean = isAcoesBloqueadasAgora() || !sessoesCarregadasAgora
    val pendingNotificationNavigationNow by rememberUpdatedState(LocalPendingNotificationNavigation.current)
    val executionFailureSeq = executionState?.failureSeq ?: 0
    var corrigindo by rememberSaveable { mutableStateOf<String?>(null) }
    var escolhendo by rememberSaveable { mutableStateOf<String?>(null) }
    var escolhido by rememberSaveable { mutableStateOf<String?>(null) }
    var pedindoBloquear by rememberSaveable { mutableStateOf(false) }
    var pedindoDesbloquear by rememberSaveable { mutableStateOf(false) }
    var separando by rememberSaveable { mutableStateOf<String?>(null) }
    var erro by rememberSaveable { mutableStateOf<String?>(null) }
    fun atualizarErro(mensagem: String?) {
        erro = mensagem
        onErroMudouAgora(mensagem)
    }
    // Ação iniciada por esta folha: após giro, fecha quando o banco refletir a mudança ou traz a falha para dentro da folha.
    var acaoEmCurso by rememberSaveable { mutableStateOf<String?>(null) }
    var acaoAlvos by rememberSaveable { mutableStateOf<String?>(null) }
    var falhaSeqAoIniciar by rememberSaveable { mutableIntStateOf(0) }

    val itens = (detalhe.whatsapp as? BlocoWhatsApp.Conversas)?.itens.orEmpty()
    val candidatosEscolha = remember(candidatos, detalhe.clientId) {
        candidatos.filter { it.id != detalhe.clientId }
    }
    val conversaEmFoco = (escolhendo ?: corrigindo)?.let { id -> itens.firstOrNull { it.id == id } }
    // A conversa em foco sumiu (outra tela mexeu nela): a folha volta ao detalhe em vez de mostrar uma conversa que não existe.
    val etapa = when {
        escolhendo != null && (conversaEmFoco != null || escolhendo == detalhe.jaTenhoConversaId) -> Etapa.ESCOLHER
        corrigindo != null && conversaEmFoco != null -> Etapa.CORRIGIR
        else -> Etapa.DETALHE
    }
    val focoSumiu = dadosCarregados && etapa == Etapa.DETALHE && (escolhendo != null || corrigindo != null)
    LaunchedEffect(focoSumiu) {
        if (focoSumiu) {
            atualizarErro(null)
            escolhendo = null
            escolhido = null
            corrigindo = null
            separando = null
        }
    }
    LaunchedEffect(dadosCarregados, pedindoBloquear, detalhe.bloquearConversaIds) {
        if (dadosCarregados && pedindoBloquear && detalhe.bloquearConversaIds.isEmpty()) {
            pedindoBloquear = false
        }
    }
    LaunchedEffect(dadosCarregados, pedindoDesbloquear, detalhe.desbloquearConversaIds, detalhe.desbloquearPedeConfirmacao) {
        if (dadosCarregados && pedindoDesbloquear && (detalhe.desbloquearConversaIds.isEmpty() || !detalhe.desbloquearPedeConfirmacao)) {
            pedindoDesbloquear = false
        }
    }
    LaunchedEffect(dadosCarregados, separando, itens) {
        if (dadosCarregados && separando != null && itens.none { it.id == separando }) {
            separando = null
        }
    }
    LaunchedEffect(dadosCarregados, etapa, escolhido, candidatosEscolha) {
        if (dadosCarregados && etapa == Etapa.ESCOLHER && escolhido != null && candidatosEscolha.none { it.id == escolhido }) {
            escolhido = null
        }
    }

    LaunchedEffect(
        dadosCarregados,
        sessoesCarregadas,
        host.busy,
        executionState?.busy,
        acaoEmCurso,
        acaoAlvos,
        detalhe,
        falhaSeqAoIniciar,
        executionFailureSeq,
    ) {
        val acao = acaoEmCurso ?: return@LaunchedEffect
        val emExecucao = host.busy ||
            executionState?.busy == true ||
            executionState?.inFlight?.get() == true
        if (emExecucao) return@LaunchedEffect
        if (executionFailureSeq > falhaSeqAoIniciar) {
            acaoEmCurso = null
            acaoAlvos = null
            if (!pendingNotificationNavigationNow) {
                executionState?.claimFailure()?.let { atualizarErro(it) }
            }
            return@LaunchedEffect
        }
        // Só "devolver" depende das sessões: com a leitura delas falhando, as outras ações ainda fecham a folha.
        if (!dadosCarregados || (acao == "devolver" && !sessoesCarregadas)) return@LaunchedEffect
        val alvos = acaoAlvos.orEmpty().split("\u0000").filter { it.isNotEmpty() }
        val concluida = when (acao) {
            "devolver" -> alvos.singleOrNull()?.let { id -> detalhe.devolverConversaId != id } == true
            // Todos: o robô pode ter bloqueado sozinho só um dos números enquanto o app estava morto.
            "bloquear" -> alvos.isNotEmpty() && alvos.none { it in detalhe.bloquearConversaIds }
            "desbloquear" -> alvos.any { it !in detalhe.desbloquearConversaIds }
            "separar" -> alvos.singleOrNull()?.let { id -> itens.none { it.id == id } } == true
            "religar" -> alvos.singleOrNull()?.let { id ->
                itens.none { it.id == id } && detalhe.jaTenhoConversaId != id
            } == true
            else -> false
        }
        val contadorRecomecou = executionFailureSeq < falhaSeqAoIniciar
        if (concluida) {
            if (contadorRecomecou) falhaSeqAoIniciar = executionFailureSeq
            acaoEmCurso = null
            acaoAlvos = null
            onFechar()
            return@LaunchedEffect
        }
        if (contadorRecomecou || executionState != null) {
            // O Android matou o app antes de gravar ou o Flow ainda não trouxe a gravação após giro: o banco responde.
            val confirmadaNoBanco = try {
                withContext(Dispatchers.IO) {
                    acoes.acaoConfirmadaNoBanco(acao, alvos, detalhe.clientId, clientesNowEpochMs())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (contadorRecomecou) falhaSeqAoIniciar = executionFailureSeq
            acaoEmCurso = null
            acaoAlvos = null
            if (confirmadaNoBanco) onFechar()
        }
    }

    fun rodar(acao: String, alvos: List<String>, bloco: suspend () -> String) {
        if (isBusyNow()) return
        atualizarErro(null)
        falhaSeqAoIniciar = executionState?.failureSeq ?: 0
        acaoEmCurso = acao
        acaoAlvos = alvos.joinToString("\u0000")
        host.execute {
            runInsideOverlay(
                onError = {
                    acaoEmCurso = null
                    acaoAlvos = null
                    atualizarErro(it)
                },
                isActive = sheetMounted::get,
                block = bloco,
            )
        }
    }

    suspend fun desbloquear(ids: List<String>): String {
        val sobrou = finishDespiteRotation {
            if (acoes.desbloquear(ids, clientesNowEpochMs()) == 0) {
                throw FeedbackNotice(ClientesTextos.CONVERSA_NAO_ENCONTRADA)
            }
            acoes.marcadorQueFicou(ids)
        }
        updateScreenAfterSave(isActive = sheetMounted::get) {
            acaoEmCurso = null
            acaoAlvos = null
            atualizarErro(null)
            onFechar()
        }
        return if (sobrou) ClientesTextos.DESBLOQUEADA_COM_MARCADOR else ClientesTextos.DESBLOQUEADA
    }

    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { alvo ->
            alvo != SheetValue.Hidden || canDismissClientesSheet(isBusyNow())
        },
    )
    val fechamento = rememberFechamentoDaFolha(
        sheetState = sheetState,
        podeFechar = canDismissClientesSheet(host.busy || currentExecutionState?.busy == true),
        onFechar = {
            if (canDismissClientesSheet(isBusyNow())) onFechar()
        },
        podeFecharAoVivo = {
            canDismissClientesSheet(isBusyNow())
        },
    )
    ModalBottomSheet(
        onDismissRequest = fechamento.aoDispensar,
        modifier = Modifier.topoLivreDaFolha(),
        sheetState = sheetState,
        properties = FolhaSemVoltarProprio,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        VoltarDaFolha(
            fechamento,
            passoAnterior = when (etapa) {
                Etapa.DETALHE -> null
                Etapa.CORRIGIR -> ({
                    if (!isBusyNow()) {
                        atualizarErro(null)
                        corrigindo = null
                    }
                })
                Etapa.ESCOLHER -> ({
                    if (!isBusyNow()) {
                        atualizarErro(null)
                        escolhido = null
                        escolhendo = null
                    }
                })
            },
        )
        when (etapa) {
            Etapa.DETALHE -> Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .ladosLivres()
                    .navigationBarsPadding()
                    .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            ) {
                DetalheConteudo(
                    detalhe = detalhe,
                    ocupado = acoesBloqueadas,
                    devolverBloqueado = devolverBloqueado,
                    erro = erro,
                    onEditar = { if (!isAcoesBloqueadasAgora()) onEditar() },
                    onDevolver = { id ->
                        if (isDevolverBloqueadoAgora()) return@DetalheConteudo
                        rodar("devolver", listOf(id)) {
                            when (finishDespiteRotation { bindings.returnToRobot(id) }) {
                                ReturnToRobotResult.RETURNED -> {
                                    updateScreenAfterSave(isActive = sheetMounted::get) {
                                        acaoEmCurso = null
                                        acaoAlvos = null
                                        atualizarErro(null)
                                        onFechar()
                                    }
                                    ClientesTextos.DEVOLVIDA
                                }
                                ReturnToRobotResult.CLIENT_LINKED_ELSEWHERE -> throw FeedbackNotice(CLIENT_LINKED_ELSEWHERE_MESSAGE)
                                ReturnToRobotResult.MAINTENANCE -> throw FeedbackNotice(ClientesTextos.AGUARDE_COPIA)
                                ReturnToRobotResult.NOT_WAITING,
                                ReturnToRobotResult.FAILED,
                                -> throw FeedbackNotice(ClientesTextos.DEVOLVER_FALHOU)
                            }
                        }
                    },
                    onBloquear = { if (!isAcoesBloqueadasAgora()) pedindoBloquear = true },
                    onBloquearAntes = onBloquearAntes?.let { callback ->
                        { clientId: String, nomeNoWhatsApp: String ->
                            if (!isAcoesBloqueadasAgora()) callback(clientId, nomeNoWhatsApp)
                        }
                    },
                    onDesbloquear = { ids ->
                        if (isAcoesBloqueadasAgora()) return@DetalheConteudo
                        // O robô vai parar na outra conversa ativa: pergunta antes. Nos outros casos desbloqueia direto.
                        if (detalhe.desbloquearPedeConfirmacao) {
                            pedindoDesbloquear = true
                        } else {
                            rodar("desbloquear", ids) { desbloquear(ids) }
                        }
                    },
                    onJaTenho = { id ->
                        if (isAcoesBloqueadasAgora()) return@DetalheConteudo
                        atualizarErro(null)
                        escolhido = null
                        escolhendo = id
                    },
                    onCorrigir = { id ->
                        if (isAcoesBloqueadasAgora()) return@DetalheConteudo
                        atualizarErro(null)
                        corrigindo = id
                    },
                )
            }
            Etapa.CORRIGIR -> Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .ladosLivres()
                    .navigationBarsPadding()
                    .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            ) {
                val item = requireNotNull(conversaEmFoco)
                CorrigirConversaConteudo(
                    nomeDoCliente = detalhe.nome,
                    item = item,
                    duasConversas = itens.count { !it.bloqueada } > 1,
                    ocupado = acoesBloqueadas,
                    erro = erro,
                    onVoltar = {
                        if (!isBusyNow()) {
                            atualizarErro(null)
                            corrigindo = null
                        }
                    },
                    onOutroCliente = {
                        if (isAcoesBloqueadasAgora()) return@CorrigirConversaConteudo
                        atualizarErro(null)
                        escolhido = null
                        escolhendo = item.id
                    },
                    onSeparar = { if (!isAcoesBloqueadasAgora()) separando = item.id },
                )
            }
            Etapa.ESCOLHER -> {
                val id = requireNotNull(escolhendo)
                EscolherClienteConteudo(
                    titulo = if (corrigindo != null) ClientesTextos.OUTRO_CLIENTE else ClientesTextos.BOTAO_JA_TENHO,
                    candidatos = candidatosEscolha,
                    escolhido = escolhido,
                    ocupado = acoesBloqueadas,
                    erro = erro,
                    onEscolher = { if (!isAcoesBloqueadasAgora()) escolhido = it },
                    onVoltar = {
                        if (!isBusyNow()) {
                            atualizarErro(null)
                            escolhido = null
                            escolhendo = null
                        }
                    },
                    onConfirmar = confirmar@{
                        if (isAcoesBloqueadasAgora()) return@confirmar
                        val clienteId = escolhido ?: return@confirmar
                        rodar("religar", listOf(id)) {
                            val (religou, outroCliente) = finishDespiteRotation {
                                val ok = acoes.religarELimpar(id, clienteId, clientesNowEpochMs())
                                val elsewhere = if (ok) false else bindings.clientLinkedElsewhere(id, clienteId)
                                ok to elsewhere
                            }
                            when {
                                religou -> {
                                    updateScreenAfterSave(isActive = sheetMounted::get) {
                                        acaoEmCurso = null
                                        acaoAlvos = null
                                        atualizarErro(null)
                                        onFechar()
                                    }
                                    ClientesTextos.CLIENTE_ATUALIZADO
                                }
                                outroCliente -> throw FeedbackNotice(CLIENT_LINKED_ELSEWHERE_MESSAGE)
                                else -> throw FeedbackNotice(ClientesTextos.TROCAR_FALHOU)
                            }
                        }
                    },
                    dadosCarregados = dadosCarregados,
                )
            }
        }
    }

    if (pedindoBloquear) {
        ConfirmacaoPilula(
            titulo = blockConfirmationTitle(detalhe.nome),
            mensagem = BLOCK_CONFIRMATION_MESSAGE,
            confirmar = ClientesTextos.BOTAO_BLOQUEAR,
            destrutiva = true,
            ocupado = host.busy || currentExecutionState?.busy == true,
            onConfirmar = {
                if (isAcoesBloqueadasAgora()) return@ConfirmacaoPilula
                pedindoBloquear = false
                val ids = detalhe.bloquearConversaIds
                val avisoTexto = ClientesTextos.bloqueadoAviso(detalhe.nome)
                val avisoSemDesfazer = ClientesTextos.bloqueadoSemDesfazerAviso(detalhe.nome)
                rodar("bloquear", ids) {
                    // Foto e bloqueio numa transação só: uma mensagem entre os dois não pode sumir no Desfazer.
                    val fotos = finishDespiteRotation { acoes.bloquearComFotos(ids) }
                    if (fotos.isEmpty()) throw FeedbackNotice(ClientesTextos.CONVERSA_NAO_ENCONTRADA)
                    val mostrouFaixa = updateScreenAfterSave(isActive = sheetMounted::get) {
                        acaoEmCurso = null
                        acaoAlvos = null
                        atualizarErro(null)
                        onBloqueou(avisoTexto, fotos)
                        onFechar()
                    }
                    // Sem giro, a faixa Desfazer é o aviso (03d) e o topo não repete; após giro a foto não existe mais.
                    if (mostrouFaixa) "" else avisoSemDesfazer
                }
            },
            onCancelar = { if (!isBusyNow()) pedindoBloquear = false },
            confirmarHabilitado = !host.busy && currentExecutionState?.busy != true && dadosCarregados,
        )
    }
    if (pedindoDesbloquear) {
        ConfirmacaoPilula(
            titulo = ClientesTextos.desbloquearTitulo(detalhe.nome),
            mensagem = ClientesTextos.DESBLOQUEAR_AVISO,
            confirmar = ClientesTextos.BOTAO_DESBLOQUEAR,
            destrutiva = false,
            ocupado = host.busy || currentExecutionState?.busy == true,
            onConfirmar = {
                if (isAcoesBloqueadasAgora()) return@ConfirmacaoPilula
                pedindoDesbloquear = false
                val ids = detalhe.desbloquearConversaIds
                rodar("desbloquear", ids) { desbloquear(ids) }
            },
            onCancelar = { if (!isBusyNow()) pedindoDesbloquear = false },
            confirmarHabilitado = !host.busy && currentExecutionState?.busy != true && dadosCarregados,
        )
    }
    val idParaSeparar = separando
    if (idParaSeparar != null) {
        val item = itens.firstOrNull { it.id == idParaSeparar }
        ConfirmacaoPilula(
            titulo = separateConfirmationTitle(item?.nomeNoWhatsApp.orEmpty(), detalhe.nome),
            mensagem = separateConfirmationMessage(detalhe.nome),
            confirmar = ClientesTextos.SEPARAR,
            destrutiva = false,
            ocupado = host.busy || currentExecutionState?.busy == true,
            onConfirmar = {
                if (isAcoesBloqueadasAgora()) return@ConfirmacaoPilula
                separando = null
                rodar("separar", listOf(idParaSeparar)) {
                    if (!finishDespiteRotation { bindings.separate(idParaSeparar, clientesNowEpochMs()) }) {
                        throw FeedbackNotice(ClientesTextos.SEPARAR_FALHOU)
                    }
                    updateScreenAfterSave(isActive = sheetMounted::get) {
                        acaoEmCurso = null
                        acaoAlvos = null
                        atualizarErro(null)
                        onFechar()
                    }
                    ClientesTextos.CONVERSA_SEPARADA
                }
            },
            onCancelar = { if (!isBusyNow()) separando = null },
            confirmarHabilitado = !host.busy && currentExecutionState?.busy != true && dadosCarregados,
        )
    }
}

@Composable
private fun DetalheConteudo(
    detalhe: ClienteDetalheModelo,
    ocupado: Boolean,
    erro: String?,
    onEditar: () -> Unit,
    onDevolver: (String) -> Unit,
    onBloquear: () -> Unit,
    onBloquearAntes: ((String, String) -> Unit)?,
    onDesbloquear: (List<String>) -> Unit,
    onJaTenho: (String) -> Unit,
    onCorrigir: (String) -> Unit,
    devolverBloqueado: Boolean = ocupado,
) {
    val cores = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        val densidade = LocalDensity.current
        val medidor = rememberTextMeasurer()
        val estiloBase = MaterialTheme.typography.headlineSmall
        val larguraPx = constraints.maxWidth
        val estilo = remember(detalhe.nome, estiloBase, larguraPx, densidade, medidor) {
            estiloSemPartirPalavra(detalhe.nome, estiloBase, larguraPx, medidor)
        }
        val larguraMinima = remember(detalhe.nome, estilo, densidade, medidor) {
            maiorPalavraPx(detalhe.nome, estilo, medidor)
        }
        AoLadoOuEmbaixo(
            principal = {
                Text(
                    text = detalhe.nome,
                    style = estilo,
                    color = cores.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
            },
            lateral = {
                if (detalhe.podeEditar) {
                    BotaoEditar(enabled = !ocupado, onClick = onEditar)
                }
            },
            modifier = Modifier.fillMaxWidth(),
            larguraMinima = larguraMinima,
            vao = 12.dp,
            vaoEmbaixo = 6.dp,
        )
    }
    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        detalhe.subtitulos.forEach {
            Text(text = it, style = MaterialTheme.typography.bodyMedium, color = cores.onSurfaceVariant)
        }
    }
    HorizontalDivider(modifier = Modifier.padding(top = 16.dp, bottom = 20.dp), color = cores.outlineVariant)
    Text(
        text = ClientesTextos.SECAO_ROBO,
        style = MaterialTheme.typography.labelMedium,
        color = cores.onSurfaceVariant,
        modifier = Modifier.semantics { heading() },
    )
    Spacer(Modifier.height(12.dp))
    StatusLinha(detalhe.status)
    if (erro != null) {
        Text(
            text = erro,
            style = MaterialTheme.typography.bodyMedium,
            color = cores.error,
            modifier = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Assertive },
        )
    }
    Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        detalhe.devolverConversaId?.let { id ->
            BotaoDetalhe(ClientesTextos.BOTAO_DEVOLVER, Icons.Outlined.Refresh, Estilo.SUAVE, !devolverBloqueado) { onDevolver(id) }
        }
        detalhe.jaTenhoConversaId?.let { id ->
            BotaoDetalhe(ClientesTextos.BOTAO_JA_TENHO, Icons.Outlined.PersonOutline, Estilo.NEUTRO, !ocupado) { onJaTenho(id) }
        }
        if (detalhe.bloquearConversaIds.isNotEmpty()) {
            BotaoDetalhe(ClientesTextos.BOTAO_BLOQUEAR, Icons.Outlined.Block, Estilo.PERIGO, !ocupado, onClick = onBloquear)
        }
        val antes = detalhe.bloquearAntes
        if (antes != null && onBloquearAntes != null) {
            BotaoDetalhe(
                rotulo = ClientesTextos.BOTAO_BLOQUEAR,
                icone = Icons.Outlined.Block,
                estilo = if (antes.repetido) Estilo.DESLIGADO else Estilo.PERIGO,
                habilitado = !ocupado && !antes.repetido,
            ) { if (!antes.repetido) onBloquearAntes(antes.clientId, antes.nomeNoWhatsApp) }
            if (antes.repetido) {
                Text(
                    text = ClientesTextos.DICA_NOME_REPETIDO,
                    style = MaterialTheme.typography.bodySmall,
                    color = cores.onSurfaceVariant,
                )
            }
        }
        if (detalhe.desbloquearConversaIds.isNotEmpty()) {
            BotaoDetalhe(ClientesTextos.BOTAO_DESBLOQUEAR, null, Estilo.NEUTRO, !ocupado) { onDesbloquear(detalhe.desbloquearConversaIds) }
        }
        detalhe.dicaSemConversa?.let {
            Text(text = it, style = MaterialTheme.typography.bodyMedium, color = cores.onSurfaceVariant)
        }
    }
    when (val bloco = detalhe.whatsapp) {
        is BlocoWhatsApp.Conversas -> {
            SecaoWhatsApp()
            bloco.itens.forEach { item ->
                val textoAparece = ClientesTextos.apareceComo(item.nomeNoWhatsApp)
                BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    val densidade = LocalDensity.current
                    val medidor = rememberTextMeasurer()
                    val estiloBase = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp)
                    val larguraPx = constraints.maxWidth
                    val estilo = remember(textoAparece, estiloBase, larguraPx, densidade, medidor) {
                        estiloSemPartirPalavra(textoAparece, estiloBase, larguraPx, medidor)
                    }
                    val larguraMinima = remember(textoAparece, estilo, densidade, medidor) {
                        maiorPalavraPx(textoAparece, estilo, medidor)
                    }
                    AoLadoOuEmbaixo(
                        principal = {
                            Text(
                                text = textoAparece,
                                style = estilo,
                                color = cores.onSurface,
                            )
                        },
                        lateral = {
                            Box(
                                modifier = Modifier
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .clickable(enabled = !ocupado, role = Role.Button) { onCorrigir(item.id) }
                                    .semantics {
                                        contentDescription = "Corrigir conversa ${item.nomeNoWhatsApp}"
                                    },
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                Text(
                                    text = ClientesTextos.CORRIGIR,
                                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                                    color = cores.primary,
                                    modifier = Modifier.clearAndSetSemantics {},
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        larguraMinima = larguraMinima,
                        vao = 12.dp,
                        vaoEmbaixo = 4.dp,
                    )
                }
            }
        }
        is BlocoWhatsApp.LadoALado -> {
            SecaoWhatsApp()
            LinhaNome(ClientesTextos.NOME_NO_APP, bloco.nomeNoApp)
            bloco.nomeNoWhatsApp?.let { LinhaNome(ClientesTextos.NOME_NO_WHATSAPP, it) }
            Text(
                text = bloco.dica,
                style = MaterialTheme.typography.bodySmall,
                color = cores.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        BlocoWhatsApp.Nenhum -> Unit
    }
}

@Composable
private fun SecaoWhatsApp() {
    val cores = MaterialTheme.colorScheme
    HorizontalDivider(modifier = Modifier.padding(top = 16.dp, bottom = 20.dp), color = cores.outlineVariant)
    Text(
        text = ClientesTextos.SECAO_WHATSAPP,
        style = MaterialTheme.typography.labelMedium,
        color = cores.onSurfaceVariant,
        modifier = Modifier
            .padding(bottom = 4.dp)
            .semantics { heading() },
    )
}

@Composable
private fun LinhaNome(rotulo: String, valor: String) {
    val cores = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = 28.dp)) {
        val densidade = LocalDensity.current
        val medidor = rememberTextMeasurer()
        val larguraPx = constraints.maxWidth
        val estiloRotuloBase = MaterialTheme.typography.bodySmall
        val estiloValorBase = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium)
        val estiloRotulo = remember(rotulo, estiloRotuloBase, larguraPx, densidade, medidor) {
            estiloSemPartirPalavra(rotulo, estiloRotuloBase, larguraPx, medidor)
        }
        val estiloValor = remember(valor, estiloValorBase, larguraPx, densidade, medidor) {
            estiloSemPartirPalavra(valor, estiloValorBase, larguraPx, medidor)
        }
        val larguraMinima = remember(rotulo, estiloRotulo, densidade, medidor) {
            maiorPalavraPx(rotulo, estiloRotulo, medidor)
        }
        AoLadoOuEmbaixo(
            principal = {
                Text(
                    text = rotulo,
                    style = estiloRotulo,
                    color = cores.onSurfaceVariant,
                )
            },
            lateral = {
                Text(
                    text = valor,
                    style = estiloValor,
                    color = cores.onSurface,
                )
            },
            modifier = Modifier.fillMaxWidth(),
            larguraMinima = larguraMinima,
            vao = 12.dp,
            vaoEmbaixo = 4.dp,
        )
    }
}

@Composable
private fun StatusLinha(status: StatusDetalhe) {
    val cores = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.Top) {
        Box(Modifier.width(28.dp).padding(top = 3.dp)) {
            val icone = status.icone
            if (icone != null) {
                val tom = when (icone) {
                    ConversaIcone.MAO, ConversaIcone.BALOES, ConversaIcone.INTERROGACAO, ConversaIcone.ALERTA -> BarberColors.WaitingDot
                    else -> cores.onSurfaceVariant
                }
                Icon(imageVector = icone.imageVector(), contentDescription = null, tint = tom, modifier = Modifier.size(19.dp))
            } else {
                val cor = when (status.ponto) {
                    PontoStatus.VERDE -> BarberColors.Ok
                    PontoStatus.ESCURO -> cores.onSurfaceVariant
                    else -> cores.outline
                }
                Box(Modifier.padding(start = 4.dp, top = 5.dp).size(9.dp).clip(CircleShape).background(cor))
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = status.titulo,
                style = MaterialTheme.typography.titleMedium,
                color = cores.onSurface,
                modifier = if (status.carregando) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
            )
            Text(text = status.texto, style = MaterialTheme.typography.bodyMedium, color = cores.onSurfaceVariant)
            status.quandoLigar?.let {
                Text(text = it, style = MaterialTheme.typography.bodyMedium, color = cores.onSurface, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

/** "Editar": pílula de 40 dp desenhada, com área de toque de 48 dp. */
@Composable
private fun BotaoEditar(enabled: Boolean, onClick: () -> Unit) {
    val cores = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.heightIn(min = 40.dp),
            shape = RoundedCornerShape(20.dp),
            color = cores.surface,
            border = BorderStroke(1.dp, if (enabled) cores.outline else cores.outlineVariant),
        ) {
            Row(Modifier.padding(horizontal = 18.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Edit, contentDescription = null, tint = cores.onSurface, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = ClientesTextos.BOTAO_EDITAR,
                    style = MaterialTheme.typography.labelLarge,
                    color = cores.onSurface,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun BotaoDetalhe(rotulo: String, icone: ImageVector?, estilo: Estilo, habilitado: Boolean, onClick: () -> Unit) {
    val cores = MaterialTheme.colorScheme
    val fundo: Color
    val tom: Color
    val borda: BorderStroke?
    when (estilo) {
        Estilo.SUAVE -> { fundo = cores.primaryContainer; tom = cores.onPrimaryContainer; borda = null }
        Estilo.PERIGO -> { fundo = cores.surface; tom = cores.error; borda = BorderStroke(1.5.dp, cores.error) }
        Estilo.NEUTRO -> { fundo = cores.surface; tom = cores.onSurface; borda = BorderStroke(1.dp, cores.outline) }
        Estilo.DESLIGADO -> { fundo = cores.surfaceVariant; tom = cores.onSurfaceVariant.copy(alpha = 0.8f); borda = null }
    }
    Surface(
        onClick = onClick,
        enabled = habilitado,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { role = Role.Button },
        shape = RoundedCornerShape(24.dp),
        color = fundo,
        contentColor = tom,
        border = borda,
    ) {
        Row(
            modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icone != null) {
                Icon(icone, contentDescription = null, tint = tom, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = rotulo,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                color = tom,
                textAlign = TextAlign.Center,
            )
        }
    }
}
