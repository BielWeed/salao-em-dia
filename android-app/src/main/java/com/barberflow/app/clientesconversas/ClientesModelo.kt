package com.barberflow.app.clientesconversas

import com.barberflow.app.barbearia.ClientStatusLabel
import com.barberflow.app.barbearia.SEARCH_WHITESPACE
import com.barberflow.app.barbearia.buildClientStatuses
import com.barberflow.app.barbearia.digitsOnly
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.formatShortDayMonth
import com.barberflow.app.barbearia.nameInitials
import com.barberflow.app.barbearia.normalizeSearchText
import com.barberflow.app.barbearia.phoneMatchesDigitQuery
import com.barberflow.app.barbearia.sortClientsForDisplay
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.contactNameKey120
import com.barberflow.app.contatos.decodeOrigem
import com.barberflow.app.contatos.isContactPreBlock
import com.barberflow.app.contatos.isMatchableLabel
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.sharedClientIds
import java.text.Collator
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** Os três filtros da tela Clientes. */
internal enum class FiltroClientes { TODOS, COM_VOCE, BLOQUEADOS }

/** Qual cartão vazio (ou de erro) mostrar. Nulo: só as linhas. Só o [ERRO] convive com linhas (02d: os clientes foram lidos). */
internal enum class VazioClientes { ERRO, TODOS, COM_VOCE, BLOQUEADOS, SEM_RESULTADO }

/**
 * Uma linha da lista: uma PESSOA (um cliente com todas as conversas dele, ou uma conversa de quem não é cliente, ou um
 * marcador de "bloquear antes de escrever"). Os textos já saem prontos para o filtro em que a linha aparece.
 */
internal data class ClienteLinhaModelo(
    /** Estável entre recargas (chave do LazyColumn): "c:" + id do cliente, ou "w:" + id da conversa. */
    val chave: String,
    val clientId: String?,
    /** As conversas desta pessoa: as ativas primeiro, depois as bloqueadas. Vazio: ainda não escreveu. */
    val conversationIds: List<String>,
    val nome: String,
    /** Não é cliente: escreveu mas não tem cadastro (inclui o cadastro provisório do robô) e os marcadores sem cliente. */
    val naoECliente: Boolean,
    val bloqueado: Boolean,
    /** Só tem o marcador de "bloquear antes de escrever": a pessoa nunca escreveu. */
    val marcador: Boolean,
    /** Como se o robô geral estivesse ligado: a chave geral só muda o detalhe (telas 01 e 01b iguais). */
    val estado: ConversaEstado,
    /** Iniciais do avatar. Nulo: ícone de pessoa (quem não é cliente e não tem nome certo). */
    val iniciais: String?,
    val segundaLinha: String?,
    /** Ícone da segunda linha: nulo quando a linha é só telefone, origem ou "Escreveu…". */
    val icone: ConversaIcone?,
    /** Só em Com você: quando volta (ou por que não volta sozinho). */
    val terceiraLinha: String?,
    /** À direita do nome: "09:05", "Ontem", "28 nov", "Veio 28 nov", "Hoje, 09:30". */
    val data: String?,
    /** O [data] é de horário marcado para hoje (ganha o destaque). */
    val dataDeHoje: Boolean,
)

internal data class ClientesModelo(
    /** Cadastrados de verdade: o provisório do robô que tem conversa conta como "não é cliente" (D3). */
    val cadastrados: Int,
    val cadastradosTexto: String,
    /** D5: conversas que o robô responde e que escreveram nos últimos 30 minutos. */
    val atendendoAgora: Int,
    /** Os números dos filtros são os totais, nunca mudam com a busca. Nulos com `erro` (02d: as conversas não foram lidas). */
    val comVoce: Int?,
    val bloqueados: Int?,
    val mostraFiltros: Boolean,
    /** Só em Todos: quem escreveu e não é cliente, do mais recente para o mais antigo (D3), já filtrado pela busca. */
    val queEscreveram: List<ClienteLinhaModelo>,
    /** "Ver todos que escreveram (N)": só quando há mais de um (D6). */
    val verTodos: String?,
    /** As linhas do filtro escolhido (em Todos: os clientes; os que escreveram ficam em [queEscreveram]). */
    val linhas: List<ClienteLinhaModelo>,
    val vazio: VazioClientes?,
    /** "2 resultados em Todos": só com busca (com `erro`, não em Com você). */
    val resultados: String?,
) {
    /** O que o cartão "Escreveram e não são clientes" mostra fechado: só o mais recente. */
    val queEscreveramNoResumo: List<ClienteLinhaModelo> get() = queEscreveram.take(1)
}

/**
 * O cadastro provisório do robô (criado na primeira mensagem, nome ainda não confirmado) que tem conversa conta como
 * "não é cliente" (D3). Sem conversa, continua cliente: ninguém que tenha horário some da lista.
 */
internal fun ClientEntity.ehProvisorioDoRoboComConversa(idsComConversa: Set<String>): Boolean =
    ehProvisorioDoRobo() && id in idsComConversa

/** O robô o criou na primeira mensagem e ninguém confirmou o nome ainda. */
internal fun ClientEntity.ehProvisorioDoRobo(): Boolean = source == "whatsapp" && !nameConfirmed

private const val JANELA_ATENDENDO_MS = 30 * 60_000L
private const val MINUTO_MS = 60_000L
private const val HORA_MS = 3_600_000L
private const val ONTEM = "Ontem"
private val LOCALE_PT_BR: Locale = Locale.forLanguageTag("pt-BR")

/** Tudo que a linha precisa, ainda sem o layout do filtro. */
internal class PessoaBase(
    val chave: String,
    val clientId: String?,
    val conversationIds: List<String>,
    val nome: String,
    val naoECliente: Boolean,
    val estado: ConversaEstado,
    val bloqueado: Boolean,
    val marcador: Boolean,
    val iniciais: String?,
    /** Telefone, origem ou "Escreveu… · não é cliente": o que a segunda linha diz quando não foge do normal. */
    val basico: String,
    /** "Hoje, 09:30" ou "Veio 28 nov" (só cliente). */
    val dataVisita: String?,
    val dataVisitaHoje: Boolean,
    /** Hora, "Ontem" ou data da última mensagem. */
    val dataConversa: String?,
    val busca: List<String>,
    val clienteNomeNormalizado: String? = null,
    val clienteTelefone: String? = null,
    val clienteTelefoneNormalizado: String? = null,
) {
    val buscaNormalizada: List<String> = busca.map(::normalizeSearchText)

    /** Equivalente a `filterClients` (para cliente) e `rotuloCasa` em `busca` (para cliente e não-cliente). */
    fun casaBusca(termo: String, consulta: String, porDigitos: Boolean): Boolean {
        if (clienteNomeNormalizado != null && clienteNomeNormalizado.contains(consulta)) return true
        if (clienteTelefoneNormalizado != null && clienteTelefoneNormalizado.contains(consulta)) return true
        if (porDigitos && clienteTelefone != null && phoneMatchesDigitQuery(clienteTelefone, termo)) return true
        for (i in busca.indices) {
            if (buscaNormalizada[i].contains(consulta)) return true
            if (porDigitos && phoneMatchesDigitQuery(busca[i], termo)) return true
        }
        return false
    }
}

/**
 * Dados já preparados e indexados da tela Clientes para trocar filtro ou digitar busca sem refazer o agrupamento
 * das conversas nem renormalizar todos os textos a cada tecla. As listas ordenadas de cada filtro são calculadas sob demanda.
 */
internal class ClientesBase internal constructor(
    private val cadastrados: Int,
    private val cadastradosTexto: String,
    private val atendendoAgora: Int,
    private val totalComVoce: Int,
    private val totalBloqueados: Int,
    private val erro: Boolean,
    private val conversasCarregando: Boolean = false,
    private val zone: ZoneId,
    private val clientesDaLista: List<ClientEntity>,
    private val pessoasClientes: Map<String, PessoaBase>,
    private val semCadastroVisiveis: List<MessagingBindingEntity>,
    private val pessoaPorConversa: Map<String, PessoaBase>,
    private val todasAsPessoas: List<PessoaBase>,
) {
    private fun comparadorPorNome(): Comparator<PessoaBase> {
        val collator = Collator.getInstance(LOCALE_PT_BR).apply {
            strength = Collator.SECONDARY
            decomposition = Collator.CANONICAL_DECOMPOSITION
        }
        return Comparator { a, b ->
            collator.compare(a.nome, b.nome).takeIf { it != 0 }
                ?: a.nome.compareTo(b.nome).takeIf { it != 0 }
                ?: a.chave.compareTo(b.chave)
        }
    }

    private val todosClientesOrdenados: List<PessoaBase> by lazy {
        sortClientsForDisplay(clientesDaLista).mapNotNull { pessoasClientes[it.id] }
    }

    private val queEscreveramOrdenados: List<PessoaBase> by lazy {
        val porNome = comparadorPorNome()
        semCadastroVisiveis.filter { !it.blocked }
            .sortedWith(
                compareByDescending<MessagingBindingEntity> { it.lastSeenAt }
                    .thenBy(porNome) { pessoaPorConversa.getValue(it.conversationId) },
            )
            .map { pessoaPorConversa.getValue(it.conversationId) }
    }

    private val comVoceOrdenados: List<PessoaBase> by lazy {
        val porNome = comparadorPorNome()
        todasAsPessoas.filter { !it.bloqueado && it.estado.estaComVoce }
            .sortedWith(porNome)
            .sortedWith(compareBy(ordemComVoce) { it.estado })
    }

    private val bloqueadosOrdenados: List<PessoaBase> by lazy {
        val porNome = comparadorPorNome()
        todasAsPessoas.filter { it.bloqueado }
            .sortedWith(compareBy<PessoaBase> { if (it.nome.any(Char::isLetter)) 0 else 1 }.then(porNome))
    }

    internal fun montar(
        filtro: FiltroClientes = FiltroClientes.TODOS,
        busca: String = "",
    ): ClientesModelo {
        val consulta = normalizeSearchText(busca)
        val termo = SEARCH_WHITESPACE.replace(busca, " ").trim()
        val buscando = consulta.isNotEmpty()
        val porDigitos = buscando && digitsOnly(termo).isNotEmpty() && consulta.none { it.isLetter() }
        fun passa(p: PessoaBase) = !buscando || p.casaBusca(termo, consulta, porDigitos)

        val queEscreveram: List<ClienteLinhaModelo>
        val linhas: List<ClienteLinhaModelo>
        when (filtro) {
            FiltroClientes.TODOS -> {
                // Os clientes na ordem de sempre (alfabética pt-BR); quem escreveu e não é cliente, do mais recente ao mais antigo.
                linhas = (if (buscando) todosClientesOrdenados.filter(::passa) else todosClientesOrdenados)
                    .map { it.paraLinha(filtro, zone) }
                queEscreveram = (if (buscando) queEscreveramOrdenados.filter(::passa) else queEscreveramOrdenados)
                    .map { it.paraLinha(filtro, zone) }
            }
            FiltroClientes.COM_VOCE -> {
                // A ordem alfabética já vem de `comVoceOrdenados`, e o filtro preserva a estabilidade relativa.
                linhas = (if (buscando) comVoceOrdenados.filter(::passa) else comVoceOrdenados)
                    .map { it.paraLinha(filtro, zone) }
                queEscreveram = emptyList()
            }
            FiltroClientes.BLOQUEADOS -> {
                // Quem tem nome primeiro (alfabético); quem só tem número de telefone por último.
                linhas = (if (buscando) bloqueadosOrdenados.filter(::passa) else bloqueadosOrdenados)
                    .map { it.paraLinha(filtro, zone) }
                queEscreveram = emptyList()
            }
        }

        val semConversas = erro || conversasCarregando
        val semLinhas = linhas.isEmpty() && queEscreveram.isEmpty()
        val vazio = when {
            erro -> VazioClientes.ERRO
            conversasCarregando && filtro == FiltroClientes.COM_VOCE -> null
            !semLinhas -> null
            buscando -> VazioClientes.SEM_RESULTADO
            else -> when (filtro) {
                FiltroClientes.TODOS -> VazioClientes.TODOS
                FiltroClientes.COM_VOCE -> VazioClientes.COM_VOCE
                FiltroClientes.BLOQUEADOS -> VazioClientes.BLOQUEADOS
            }
        }
        return ClientesModelo(
            cadastrados = cadastrados,
            cadastradosTexto = cadastradosTexto,
            atendendoAgora = atendendoAgora,
            comVoce = if (semConversas) null else totalComVoce,
            bloqueados = if (erro) null else totalBloqueados,
            mostraFiltros = erro || cadastrados > 0 || totalBloqueados > 0,
            queEscreveram = queEscreveram,
            verTodos = if (queEscreveram.size > 1) ClientesTextos.verTodosQueEscreveram(queEscreveram.size) else null,
            linhas = linhas,
            vazio = vazio,
            // Com você depende das conversas: sem a leitura delas, "0 resultados" afirmaria um vazio que ninguém conferiu.
            resultados = if (buscando && !(semConversas && filtro == FiltroClientes.COM_VOCE)) {
                ClientesTextos.resultadosEm(linhas.size + queEscreveram.size, nomeDoFiltro(filtro))
            } else {
                null
            },
        )
    }
}

/**
 * Monta a base da tela Clientes a partir do que o banco tem. Puro: não lê banco, relógio nem tela, e nunca escreve.
 *
 * Uma linha por PESSOA: um cliente com duas conversas é uma linha só ("2 conversas neste cliente"). Quem escreveu e não
 * tem cadastro (conversa sem cliente, com cliente que não existe mais, ou ligada ao cadastro provisório do robô) é "não é
 * cliente". O cadastro provisório que NÃO tem conversa continua cliente, para nunca esconder quem tem horário.
 * Os números dos filtros são totais e não mudam com a busca.
 */
internal fun prepararClientesBase(
    clients: List<ClientEntity>,
    bindings: List<MessagingBindingEntity>,
    sessions: List<ConversationSessionEntity>,
    appointments: List<AppointmentEntity>,
    now: Long,
    zone: ZoneId,
    erro: Boolean = false,
    conversasCarregando: Boolean = false,
): ClientesBase {
    val semSessaoLida = !erro && conversasCarregando
    val clientePorId = clients.associateBy { it.id }
    val sessaoPorConversa = sessions.associateBy { it.conversationId }
    val compartilhados = sharedClientIds(bindings)
    val idsComConversa = bindings.mapNotNullTo(HashSet()) { it.clientId }

    fun provisorioComConversa(c: ClientEntity) = c.ehProvisorioDoRoboComConversa(idsComConversa)

    val estadoDaConversaPorId = HashMap<String, ConversaEstado>(bindings.size * 2)
    for (b in bindings) {
        estadoDaConversaPorId[b.conversationId] =
            estadoDaConversa(
                b,
                sessaoPorConversa[b.conversationId],
                compartilhados,
                now,
                roboGeralLigado = true,
                conversasLidas = !erro,
                conversasCarregando = semSessaoLida,
            )
    }

    val atendendoAgora = bindings.count { b ->
        !b.blocked && b.lastSeenAt > 0L && now >= b.lastSeenAt && now - b.lastSeenAt <= JANELA_ATENDENDO_MS &&
            estadoDaConversaPorId.getValue(b.conversationId) == ConversaEstado.RoboResponde
    }

    // Conversas de quem é cliente de verdade, por cliente; o resto é "não é cliente".
    val doCliente = HashMap<String, MutableList<MessagingBindingEntity>>()
    val deQuemNaoECliente = ArrayList<MessagingBindingEntity>()
    val reaisBloqueadasPorNome = HashMap<String, MutableList<MessagingBindingEntity>>()
    val marcadoresSoltosPorNome = HashMap<String, MutableList<MessagingBindingEntity>>()
    val donosDeMarcadorPorNome = HashMap<String, MutableSet<String>>()
    for (b in bindings) {
        val dono = b.clientId?.let { clientePorId[it] }?.takeUnless { provisorioComConversa(it) }
        if (dono != null) {
            doCliente.getOrPut(dono.id) { ArrayList() } += b
        } else {
            deQuemNaoECliente += b
        }
        if (b.blocked && isMatchableLabel(b.displayLabel)) {
            val chaveNome = contactNameKey120(b.displayLabel)
            when {
                !isContactPreBlock(b) -> reaisBloqueadasPorNome.getOrPut(chaveNome) { ArrayList(1) } += b
                dono != null -> donosDeMarcadorPorNome.getOrPut(chaveNome) { HashSet(1) } += dono.id
                else -> marcadoresSoltosPorNome.getOrPut(chaveNome) { ArrayList(1) } += b
            }
        }
    }

    // Marcador sem cliente acompanha as conversas reais bloqueadas com a mesma chave de nome, para não aparecer em linha
    // própria nem contar uma pessoa a mais quando o marcador sobrevive (contato com vários números). Se houver outro
    // marcador com o mesmo nome (possível homônimo), cada marcador segue em linha própria.
    val marcadoresAbsorvidos = HashSet<String>()
    val marcadorDaConversa = HashMap<String, MessagingBindingEntity>()
    for ((keyNome, marcadoresDoNome) in marcadoresSoltosPorNome) {
        val marcador = marcadoresDoNome.singleOrNull() ?: continue
        val reais = reaisBloqueadasPorNome[keyNome] ?: continue
        val donosDeMarcador = donosDeMarcadorPorNome[keyNome]
        if (donosDeMarcador != null) {
            val donoUnico = reais.map { real ->
                real.clientId?.let { clientePorId[it] }?.takeUnless { provisorioComConversa(it) }?.id
            }.distinct().singleOrNull()
            if (donoUnico == null || donosDeMarcador.size > 1 || donoUnico !in donosDeMarcador) continue
        }
        // Cliente que também tem conversa ativa não aparece em Bloqueados: absorvido por ele, o marcador sumiria da lista.
        val algumComConversaAtiva = reais.any { real -> real.clientId?.let { doCliente[it] }.orEmpty().any { !it.blocked } }
        if (algumComConversaAtiva) continue
        marcadoresAbsorvidos += marcador.conversationId
        val clientesJaComMarcador = HashSet<String>()
        for (real in reais) {
            val donoReal = real.clientId?.let { clientePorId[it] }?.takeUnless { provisorioComConversa(it) }
            if (donoReal != null) {
                if (clientesJaComMarcador.add(donoReal.id)) {
                    doCliente.getOrPut(donoReal.id) { ArrayList() } += marcador
                }
            } else {
                marcadorDaConversa[real.conversationId] = marcador
            }
        }
    }
    val semCadastroVisiveis = if (marcadoresAbsorvidos.isEmpty()) {
        deQuemNaoECliente
    } else {
        deQuemNaoECliente.filterNot { it.conversationId in marcadoresAbsorvidos }
    }

    val statuses = buildClientStatuses(appointments, now, zone)
    val ultimaVisita = HashMap<String, Long>()
    for (a in appointments) {
        if (a.status == "CONFIRMED" && a.startsAtEpochMs < now) {
            val anterior = ultimaVisita[a.clientId]
            if (anterior == null || a.startsAtEpochMs > anterior) ultimaVisita[a.clientId] = a.startsAtEpochMs
        }
    }

    val clientesDaLista = clients.filterNot { provisorioComConversa(it) }
    val pessoasClientes = HashMap<String, PessoaBase>(clientesDaLista.size * 2)
    for (c in clientesDaLista) {
        val conversas = doCliente[c.id].orEmpty()
        pessoasClientes[c.id] = pessoaCliente(c, conversas, estadoDaConversaPorId, statuses[c.id], ultimaVisita[c.id], now, zone)
    }
    val pessoasSemCadastro = semCadastroVisiveis.map {
        pessoaSemCadastro(
            binding = it,
            clienteProvisorio = it.clientId?.let { id -> clientePorId[id] }?.takeIf { c -> c.ehProvisorioDoRobo() },
            estado = estadoDaConversaPorId.getValue(it.conversationId),
            marcadorAbsorvido = marcadorDaConversa[it.conversationId],
            now = now,
            zone = zone,
        )
    }
    val pessoaPorConversa = pessoasSemCadastro.associateBy { it.conversationIds.first() }

    val todasAsPessoas = pessoasClientes.values + pessoasSemCadastro
    val totalComVoce = todasAsPessoas.count { !it.bloqueado && it.estado.estaComVoce }
    val totalBloqueados = todasAsPessoas.count { it.bloqueado }

    val cadastrados = clientesDaLista.size
    return ClientesBase(
        cadastrados = cadastrados,
        cadastradosTexto = ClientesTextos.cadastrados(cadastrados),
        atendendoAgora = atendendoAgora,
        totalComVoce = totalComVoce,
        totalBloqueados = totalBloqueados,
        erro = erro,
        conversasCarregando = semSessaoLida,
        zone = zone,
        clientesDaLista = clientesDaLista,
        pessoasClientes = pessoasClientes,
        semCadastroVisiveis = semCadastroVisiveis,
        pessoaPorConversa = pessoaPorConversa,
        todasAsPessoas = todasAsPessoas,
    )
}

/** Atalho conveniente para chamadas únicas; a tela reusa [prepararClientesBase] para filtrar e buscar sem recomputar tudo. */
internal fun montarClientes(
    clients: List<ClientEntity>,
    bindings: List<MessagingBindingEntity>,
    sessions: List<ConversationSessionEntity>,
    appointments: List<AppointmentEntity>,
    now: Long,
    zone: ZoneId,
    filtro: FiltroClientes = FiltroClientes.TODOS,
    busca: String = "",
    erro: Boolean = false,
    conversasCarregando: Boolean = false,
): ClientesModelo = prepararClientesBase(
    clients = clients,
    bindings = bindings,
    sessions = sessions,
    appointments = appointments,
    now = now,
    zone = zone,
    erro = erro,
    conversasCarregando = conversasCarregando,
).montar(filtro = filtro, busca = busca)

private fun nomeDoFiltro(filtro: FiltroClientes): String = when (filtro) {
    FiltroClientes.TODOS -> ClientesTextos.FILTRO_TODOS
    FiltroClientes.COM_VOCE -> ClientesTextos.FILTRO_COM_VOCE
    FiltroClientes.BLOQUEADOS -> ClientesTextos.FILTRO_BLOQUEADOS
}

private fun pessoaCliente(
    cliente: ClientEntity,
    conversas: List<MessagingBindingEntity>,
    estados: Map<String, ConversaEstado>,
    status: ClientStatusLabel?,
    ultimaVisitaMs: Long?,
    now: Long,
    zone: ZoneId,
): PessoaBase {
    val ativas = conversas.filter { !it.blocked }
    val estado: ConversaEstado
    val bloqueado: Boolean
    var marcador = false
    when {
        conversas.isEmpty() -> {
            estado = ConversaEstado.AindaNaoEscreveu
            bloqueado = false
        }
        ativas.isEmpty() -> {
            // Todas bloqueadas: se alguma é conversa de verdade, "Bloqueado"; só marcadores, "Bloqueado sem escrever".
            marcador = conversas.all { isContactPreBlock(it) }
            estado = if (marcador) ConversaEstado.BloqueadoSemEscrever else ConversaEstado.Bloqueado
            bloqueado = true
        }
        else -> {
            // Quem mais precisa de você vence (a ordem da lista Com você); sem ninguém parado, o robô responde.
            val dasAtivas = ativas.map { estados.getValue(it.conversationId) }
            estado = dasAtivas.filter { it.estaComVoce }.minWithOrNull(ordemComVoce) ?: dasAtivas.first()
            bloqueado = false
        }
    }
    val ids = ativas.map { it.conversationId } + conversas.filter { it.blocked }.map { it.conversationId }
    val telefone = formatPhone(cliente.phone)
    val visita: Pair<String?, Boolean> = when {
        status != null && status.text.isNotEmpty() -> status.text to status.isToday
        ultimaVisitaMs != null -> ClientesTextos.veio(formatShortDayMonth(diaDe(ultimaVisitaMs, zone), diaDe(now, zone).year)) to false
        else -> null to false
    }
    val maisRecente = ativas.maxOfOrNull { it.lastSeenAt } ?: 0L
    val nome = cliente.name.trim()
    return PessoaBase(
        chave = "c:${cliente.id}",
        clientId = cliente.id,
        conversationIds = ids,
        nome = nome,
        naoECliente = false,
        estado = estado,
        bloqueado = bloqueado,
        marcador = marcador,
        iniciais = nameInitials(nome),
        basico = telefone.ifEmpty { origemTexto(cliente.source) },
        dataVisita = visita.first,
        dataVisitaHoje = visita.second,
        dataConversa = dataDaConversa(maisRecente, now, zone),
        busca = conversas.mapNotNull { rotuloVisivelDoWhatsApp(it.displayLabel) },
        clienteNomeNormalizado = normalizeSearchText(nome),
        clienteTelefone = cliente.phone,
        clienteTelefoneNormalizado = normalizeSearchText(cliente.phone),
    )
}

private fun pessoaSemCadastro(
    binding: MessagingBindingEntity,
    clienteProvisorio: ClientEntity?,
    estado: ConversaEstado,
    marcadorAbsorvido: MessagingBindingEntity?,
    now: Long,
    zone: ZoneId,
): PessoaBase {
    val nome = rotuloVisivelDoWhatsApp(binding.displayLabel) ?: CONTATO_SEM_NOME
    val marcador = isContactPreBlock(binding)
    val ids = if (marcadorAbsorvido == null) listOf(binding.conversationId) else listOf(binding.conversationId, marcadorAbsorvido.conversationId)
    val extrasProvisorio = if (clienteProvisorio != null) {
        listOfNotNull(
            clienteProvisorio.name.trim().takeIf { it.isNotEmpty() && !it.startsWith("wa:", ignoreCase = true) },
            clienteProvisorio.phone.trim().takeIf { it.isNotEmpty() },
        )
    } else {
        emptyList()
    }
    return PessoaBase(
        chave = "w:${binding.conversationId}",
        clientId = null,
        conversationIds = ids,
        nome = nome,
        naoECliente = true,
        estado = estado,
        bloqueado = binding.blocked,
        marcador = marcador,
        // O marcador tem nome (o do contato): vira avatar com iniciais. Quem escreveu e não é cliente: ícone de pessoa.
        iniciais = if (marcador) nameInitials(nome) else null,
        basico = if (marcador) ClientesTextos.ORIGEM_CONTATOS else ClientesTextos.escreveuNaoECliente(quandoEscreveu(binding.lastSeenAt, now, zone)),
        dataVisita = null,
        dataVisitaHoje = false,
        dataConversa = dataDaConversa(binding.lastSeenAt, now, zone),
        // O que a tela mostra ("Contato"), nunca o rótulo cru "wa:…": buscar pelo código técnico acharia quem a tela não nomeia.
        // Quando há cadastro provisório do robô vinculado, inclui nome e telefone dele para que "Usar esse cliente" ache a linha.
        busca = (listOf(nome) + extrasProvisorio).distinct(),
    )
}

/** Nome para a conversa cujo rótulo veio vazio ou técnico ("wa:…"): nunca deixa o código aparecer na tela. */
private const val CONTATO_SEM_NOME = "Contato"

private fun origemTexto(source: String?): String = when (decodeOrigem(source)) {
    OrigemCliente.Manual -> ClientesTextos.ORIGEM_MANUAL
    OrigemCliente.Robo -> ClientesTextos.ORIGEM_ROBO
    is OrigemCliente.Contatos -> ClientesTextos.ORIGEM_CONTATOS
}

/** O layout da linha em cada filtro (as telas 01, 02 e 03). */
private fun PessoaBase.paraLinha(filtro: FiltroClientes, zone: ZoneId): ClienteLinhaModelo {
    val segunda: String?
    val icone: ConversaIcone?
    val terceira: String?
    val data: String?
    val hoje: Boolean
    when (filtro) {
        FiltroClientes.TODOS -> {
            val selo = estado.seloTodos(zone)
            segunda = selo ?: basico
            icone = if (selo != null) estado.icone else null
            terceira = null
            data = if (naoECliente) dataConversa else dataVisita
            hoje = !naoECliente && dataVisitaHoje
        }
        FiltroClientes.COM_VOCE -> {
            segunda = estado.seloComVoce() ?: basico
            icone = estado.icone
            terceira = estado.linhaDeVolta(zone)
            data = dataConversa
            hoje = false
        }
        FiltroClientes.BLOQUEADOS -> {
            segunda = basico
            icone = null
            terceira = null
            // Quem escreveu e foi bloqueado não mostra a hora (tela 03); o cliente mostra a última visita.
            data = if (naoECliente) null else dataVisita
            hoje = !naoECliente && dataVisitaHoje
        }
    }
    return ClienteLinhaModelo(
        chave = chave, clientId = clientId, conversationIds = conversationIds, nome = nome, naoECliente = naoECliente,
        bloqueado = bloqueado, marcador = marcador, estado = estado, iniciais = iniciais, segundaLinha = segunda,
        icone = icone, terceiraLinha = terceira, data = data, dataDeHoje = hoje,
    )
}

private fun diaDe(epochMs: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()

/** À direita da linha de conversa: hora se foi hoje, "Ontem", ou "28 nov". Nulo sem hora válida (marcador). */
private fun dataDaConversa(epochMs: Long, now: Long, zone: ZoneId): String? {
    if (epochMs <= 0L) return null
    val dia = diaDe(epochMs, zone)
    val hoje = diaDe(now, zone)
    return when (dia) {
        hoje -> horaCurta(epochMs, zone)
        hoje.minusDays(1) -> ONTEM
        else -> formatShortDayMonth(dia, hoje.year)
    }
}

/** "agora", "há 5 min", "há 2 h", "ontem" ou "em 28 nov" (ou "antes", se a conversa não tem hora): completa "Escreveu … · não é cliente". */
internal fun quandoEscreveu(epochMs: Long, now: Long, zone: ZoneId): String {
    // Conversa de verdade sempre tem hora; sem ela (dado antigo), não inventa um horário.
    if (epochMs <= 0L) return "antes"
    if (now <= epochMs) return "agora"
    val diff = now - epochMs
    // Relógio adiantado (mensagem "do futuro") conta como agora.
    if (diff < MINUTO_MS) return "agora"
    if (diff < HORA_MS) return "há ${diff / MINUTO_MS} min"
    val dia = diaDe(epochMs, zone)
    val hoje = diaDe(now, zone)
    return when (dia) {
        hoje -> "há ${diff / HORA_MS} h"
        hoje.minusDays(1) -> "ontem"
        else -> "em ${formatShortDayMonth(dia, hoje.year)}"
    }
}
