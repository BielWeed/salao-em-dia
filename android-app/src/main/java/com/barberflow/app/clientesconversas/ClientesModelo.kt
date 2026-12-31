package com.barberflow.app.clientesconversas

import com.barberflow.app.barbearia.PhoneDigitQuery
import com.barberflow.app.barbearia.PhoneSearchKey
import com.barberflow.app.barbearia.SEARCH_WHITESPACE
import com.barberflow.app.barbearia.buildClientStatusesFromGrouped
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.formatShortDayMonth
import com.barberflow.app.barbearia.hasSearchTextLetter
import com.barberflow.app.barbearia.nameInitials
import com.barberflow.app.barbearia.normalizeSearchText
import com.barberflow.app.barbearia.preparePhoneDigitQuery
import com.barberflow.app.barbearia.preparePhoneSearchKey
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.contactDisplayName
import com.barberflow.app.contatos.contactNameKey120
import com.barberflow.app.contatos.decodeOrigem
import com.barberflow.app.contatos.isContactPreBlock
import com.barberflow.app.contatos.isMatchableLabel
import com.barberflow.app.contatos.isReadableDisplayName
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.sharedClientIds
import java.text.CollationKey
import java.text.Collator
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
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
    /** Só em Todos: as pessoas sem cadastro, da mais recente para a mais antiga (D3), já filtradas pela busca. */
    val queEscreveram: List<ClienteLinhaModelo>,
    /** As linhas do filtro escolhido (em Todos: os clientes; os que escreveram ficam em [queEscreveram]). */
    val linhas: List<ClienteLinhaModelo>,
    val vazio: VazioClientes?,
    /** "2 resultados em Todos": só com busca (com `erro`, não em Com você). */
    val resultados: String?,
)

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
private const val STATUS_CONFIRMED = "CONFIRMED"
private const val ONTEM = "Ontem"
private val LOCALE_PT_BR: Locale = Locale.forLanguageTag("pt-BR")
private val HORA_CURTA_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

private val comparadorPessoaPorNome: Comparator<PessoaBase> = Comparator { a, b ->
    a.nomeCollationKey.compareTo(b.nomeCollationKey).takeIf { it != 0 }
        ?: a.nome.compareTo(b.nome).takeIf { it != 0 }
        ?: a.chave.compareTo(b.chave)
}

private val comparadorComVoce: Comparator<PessoaBase> = Comparator { a, b ->
    ordemComVoce.compare(a.estado, b.estado).takeIf { it != 0 }
        ?: comparadorPessoaPorNome.compare(a, b)
}

private val comparadorEstaticaPorNome: Comparator<PessoaEstatica> = Comparator { a, b ->
    a.nomeCollationKey.compareTo(b.nomeCollationKey).takeIf { it != 0 }
        ?: a.nome.compareTo(b.nome).takeIf { it != 0 }
        ?: a.chave.compareTo(b.chave)
}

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
    /** Telefone, origem ou "Escreveu…": o que a segunda linha diz quando não foge do normal. */
    val basico: String,
    /** "Hoje, 09:30" ou "Veio 28 nov" (só cliente). */
    val dataVisita: String?,
    val dataVisitaHoje: Boolean,
    /** Hora, "Ontem" ou data da última mensagem. */
    val dataConversa: String?,
    val buscaNormalizada: List<String>,
    val buscaPhoneKeys: List<PhoneSearchKey?>,
    val clienteNomeNormalizado: String?,
    val clienteTelefoneNormalizado: String?,
    val clienteTelefoneKey: PhoneSearchKey?,
    val nomeCollationKey: CollationKey,
) {
    /** Equivalente a `filterClients` (para cliente) e `rotuloCasa` em `busca` (para cliente e não-cliente). */
    fun casaBusca(consulta: String, digitQuery: PhoneDigitQuery?): Boolean {
        if (clienteNomeNormalizado != null && clienteNomeNormalizado.contains(consulta)) return true
        if (clienteTelefoneNormalizado != null && clienteTelefoneNormalizado.contains(consulta)) return true
        if (digitQuery != null && clienteTelefoneKey != null && digitQuery.matches(clienteTelefoneKey)) return true
        for (i in buscaNormalizada.indices) {
            if (buscaNormalizada[i].contains(consulta)) return true
            if (digitQuery != null) {
                val key = buscaPhoneKeys[i]
                if (key != null && digitQuery.matches(key)) return true
            }
        }
        return false
    }
}

/** Parte estática de uma pessoa (não depende de `now`): calculada uma vez por mudança dos dados. */
internal class PessoaEstatica(
    val chave: String,
    val clientId: String?,
    val conversationIds: List<String>,
    val nome: String,
    val nomeCollationKey: CollationKey,
    val nomeTemLetra: Boolean,
    val naoECliente: Boolean,
    val bloqueado: Boolean,
    val marcador: Boolean,
    val iniciais: String?,
    val basicoFixo: String?,
    val lastSeenAt: Long,
    val ultimaConversaDia: LocalDate?,
    val ultimaConversaHora: String?,
    val buscaNormalizada: List<String>,
    val buscaPhoneKeys: List<PhoneSearchKey?>,
    val clienteNomeNormalizado: String?,
    val clienteTelefoneNormalizado: String?,
    val clienteTelefoneKey: PhoneSearchKey?,
    val ativas: List<MessagingBindingEntity>,
    val estadoFixo: ConversaEstado?,
    val bindingNaoCliente: MessagingBindingEntity?,
)

/**
 * Índice estático da tela Clientes (independente de `nowEpochMs`): pré-agrupa conversas e agendamentos confirmados,
 * normaliza textos, pré-computa chaves de telefone, iniciais e chaves de ordenação pt-BR, e guarda a ordem fixa dos
 * filtros Todos, Escreveram e Bloqueados. No tick do relógio, apenas [paraInstante] recalcula os campos dependentes de `now`.
 */
internal class IndiceClientes internal constructor(
    private val cadastrados: Int,
    private val cadastradosTexto: String,
    private val totalBloqueados: Int,
    private val erro: Boolean,
    private val conversasCarregando: Boolean,
    private val zone: ZoneId,
    private val bindings: List<MessagingBindingEntity>,
    private val sessaoPorConversa: Map<String, ConversationSessionEntity>,
    private val compartilhados: Set<String>,
    private val confirmedByClient: Map<String, List<AppointmentEntity>>,
    private val todasEstaticas: List<PessoaEstatica>,
    private val todosClientesIndices: IntArray,
    private val queEscreveramIndices: IntArray,
    private val bloqueadosIndices: IntArray,
) {
    /** Menor instante futuro de expiração automática de pausa entre conversas ativas não compartilhadas. */
    internal fun proximoFimDePausaMs(nowEpochMs: Long): Long? {
        if (erro || conversasCarregando) return null
        var menor: Long? = null
        for (b in bindings) {
            if (b.blocked) continue
            if (b.clientId != null && b.clientId in compartilhados) continue
            val voltaEm = voltaEmDaPausa(b, sessaoPorConversa[b.conversationId]) ?: continue
            if (voltaEm > nowEpochMs && voltaEm < Long.MAX_VALUE && (menor == null || voltaEm < menor)) {
                menor = voltaEm
            }
        }
        return menor
    }

    internal fun paraInstante(now: Long): ClientesBase {
        val estadoDaConversaPorId = HashMap<String, ConversaEstado>(bindings.size * 2)
        var atendendoAgora = 0
        for (b in bindings) {
            val estado = estadoDaConversa(
                b,
                sessaoPorConversa[b.conversationId],
                compartilhados,
                now,
                roboGeralLigado = true,
                conversasLidas = !erro,
                conversasCarregando = conversasCarregando,
            )
            estadoDaConversaPorId[b.conversationId] = estado
            if (!b.blocked && b.lastSeenAt > 0L && now >= b.lastSeenAt && now - b.lastSeenAt <= JANELA_ATENDENDO_MS &&
                estado == ConversaEstado.RoboResponde
            ) {
                atendendoAgora++
            }
        }

        val statuses = buildClientStatusesFromGrouped(confirmedByClient, now, zone)
        val today = diaDe(now, zone)
        var totalComVoce = 0

        val todasAsPessoas = Array(todasEstaticas.size) { i ->
            val e = todasEstaticas[i]
            val estado = when {
                e.estadoFixo != null -> e.estadoFixo
                e.bindingNaoCliente != null -> estadoDaConversaPorId.getValue(e.bindingNaoCliente.conversationId)
                else -> {
                    val dasAtivas = e.ativas.map { estadoDaConversaPorId.getValue(it.conversationId) }
                    dasAtivas.filter { it.estaComVoce }.minWithOrNull(ordemComVoce) ?: dasAtivas.first()
                }
            }
            if (!e.bloqueado && estado.estaComVoce) totalComVoce++

            val dataVisita: String?
            val dataVisitaHoje: Boolean
            val clientId = e.clientId
            if (e.naoECliente || clientId == null) {
                dataVisita = null
                dataVisitaHoje = false
            } else {
                val status = statuses[clientId]
                if (status != null && status.text.isNotEmpty()) {
                    dataVisita = status.text
                    dataVisitaHoje = status.isToday
                } else {
                    val ultimaVisitaMs = ultimoConfirmadoAntesDe(confirmedByClient[clientId], now)
                    dataVisita = ultimaVisitaMs?.let {
                        ClientesTextos.veio(formatShortDayMonth(diaDe(it, zone), today.year))
                    }
                    dataVisitaHoje = false
                }
            }

            val basico = e.basicoFixo ?: ClientesTextos.escreveu(
                quandoEscreveuComDiaPrecomputado(e.lastSeenAt, now, e.ultimaConversaDia, today),
            )
            PessoaBase(
                chave = e.chave,
                clientId = e.clientId,
                conversationIds = e.conversationIds,
                nome = e.nome,
                naoECliente = e.naoECliente,
                estado = estado,
                bloqueado = e.bloqueado,
                marcador = e.marcador,
                iniciais = e.iniciais,
                basico = basico,
                dataVisita = dataVisita,
                dataVisitaHoje = dataVisitaHoje,
                dataConversa = dataDaConversaPrecomputada(e.ultimaConversaDia, e.ultimaConversaHora, today),
                buscaNormalizada = e.buscaNormalizada,
                buscaPhoneKeys = e.buscaPhoneKeys,
                clienteNomeNormalizado = e.clienteNomeNormalizado,
                clienteTelefoneNormalizado = e.clienteTelefoneNormalizado,
                clienteTelefoneKey = e.clienteTelefoneKey,
                nomeCollationKey = e.nomeCollationKey,
            )
        }

        return ClientesBase(
            cadastrados = cadastrados,
            cadastradosTexto = cadastradosTexto,
            atendendoAgora = atendendoAgora,
            totalComVoce = totalComVoce,
            totalBloqueados = totalBloqueados,
            erro = erro,
            conversasCarregando = conversasCarregando,
            zone = zone,
            todasAsPessoas = todasAsPessoas,
            todosClientesIndices = todosClientesIndices,
            queEscreveramIndices = queEscreveramIndices,
            bloqueadosIndices = bloqueadosIndices,
        )
    }
}

/**
 * Dados já preparados e indexados da tela Clientes para trocar filtro ou digitar busca sem refazer o agrupamento
 * das conversas nem renormalizar todos os textos a cada tecla. As listas de Todos, Escreveram e Bloqueados já chegam
 * pré-ordenadas de [IndiceClientes]; apenas Com você é ordenada sob demanda com chaves pré-computadas.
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
    private val todasAsPessoas: Array<PessoaBase>,
    private val todosClientesIndices: IntArray,
    private val queEscreveramIndices: IntArray,
    private val bloqueadosIndices: IntArray,
) {
    private val comVoceIndices: IntArray by lazy {
        val indices = ArrayList<Int>()
        for (i in todasAsPessoas.indices) {
            val pessoa = todasAsPessoas[i]
            if (!pessoa.bloqueado && pessoa.estado.estaComVoce) indices += i
        }
        indices.sortWith { a, b -> comparadorComVoce.compare(todasAsPessoas[a], todasAsPessoas[b]) }
        indices.toIntArray()
    }

    private fun mapearIndices(
        indices: IntArray,
        filtro: FiltroClientes,
        buscando: Boolean,
        consulta: String,
        digitQuery: PhoneDigitQuery?,
    ): List<ClienteLinhaModelo> {
        if (indices.isEmpty()) return emptyList()
        val result = ArrayList<ClienteLinhaModelo>(indices.size)
        for (idx in indices) {
            val pessoa = todasAsPessoas[idx]
            if (!buscando || pessoa.casaBusca(consulta, digitQuery)) {
                result += pessoa.paraLinha(filtro, zone)
            }
        }
        return result
    }

    internal fun montar(
        filtro: FiltroClientes = FiltroClientes.TODOS,
        busca: String = "",
    ): ClientesModelo {
        val consulta = normalizeSearchText(busca)
        val termo = SEARCH_WHITESPACE.replace(busca, " ").trim()
        val buscando = consulta.isNotEmpty()
        val digitQuery = if (buscando && !hasSearchTextLetter(consulta)) {
            preparePhoneDigitQuery(termo)
        } else {
            null
        }

        val queEscreveram: List<ClienteLinhaModelo>
        val linhas: List<ClienteLinhaModelo>
        when (filtro) {
            FiltroClientes.TODOS -> {
                // Os clientes na ordem de sempre (alfabética pt-BR); quem escreveu e não é cliente, do mais recente ao mais antigo.
                linhas = mapearIndices(todosClientesIndices, filtro, buscando, consulta, digitQuery)
                queEscreveram = mapearIndices(queEscreveramIndices, filtro, buscando, consulta, digitQuery)
            }
            FiltroClientes.COM_VOCE -> {
                // A ordem por estado e alfabética pt-BR já vem de `comVoceIndices`, e o filtro preserva a estabilidade relativa.
                linhas = mapearIndices(comVoceIndices, filtro, buscando, consulta, digitQuery)
                queEscreveram = emptyList()
            }
            FiltroClientes.BLOQUEADOS -> {
                // Quem tem nome primeiro (alfabético); quem só tem número de telefone por último.
                linhas = mapearIndices(bloqueadosIndices, filtro, buscando, consulta, digitQuery)
                queEscreveram = emptyList()
            }
        }

        val semConversas = erro || conversasCarregando
        // Sem busca, quem não tem cadastro fica no cartão próprio: a lista de Todos é só de clientes e pode estar vazia com gente lá.
        val semLinhas = linhas.isEmpty() && (queEscreveram.isEmpty() || !buscando)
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
            // Com alguém esperando a dona os filtros ficam mesmo sem nenhum cliente: Com você é onde essa pessoa aparece.
            mostraFiltros = erro || cadastrados > 0 || totalBloqueados > 0 || totalComVoce > 0,
            queEscreveram = queEscreveram,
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
 * Pré-computa a parte estática da tela Clientes (independente de `nowEpochMs`). A tela guarda o índice enquanto os dados
 * não mudam e chama [IndiceClientes.paraInstante] no tick de relógio sem refazer normalização, chaves ou ordenação.
 */
internal fun prepararIndiceClientes(
    clients: List<ClientEntity>,
    bindings: List<MessagingBindingEntity>,
    sessions: List<ConversationSessionEntity>,
    appointments: List<AppointmentEntity>,
    zone: ZoneId,
    erro: Boolean = false,
    conversasCarregando: Boolean = false,
): IndiceClientes {
    val semSessaoLida = !erro && conversasCarregando
    val clientePorId = clients.associateBy { it.id }
    val sessaoPorConversa = sessions.associateBy { it.conversationId }
    val compartilhados = sharedClientIds(bindings)
    val idsComConversa = bindings.mapNotNullTo(HashSet()) { it.clientId }

    fun provisorioComConversa(c: ClientEntity) = c.ehProvisorioDoRoboComConversa(idsComConversa)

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

    val confirmedByClient = if (appointments.isEmpty()) {
        emptyMap()
    } else {
        appointments.filter { it.status == STATUS_CONFIRMED }.groupBy { it.clientId }
    }

    val collator = Collator.getInstance(LOCALE_PT_BR).apply {
        strength = Collator.SECONDARY
        decomposition = Collator.CANONICAL_DECOMPOSITION
    }

    val clientesDaLista = clients.filterNot { provisorioComConversa(it) }
    val todasEstaticas = ArrayList<PessoaEstatica>(clientesDaLista.size + semCadastroVisiveis.size)
    val indiceCliente = ArrayList<Int>(clientesDaLista.size)
    val indiceSemCadastroAtivo = ArrayList<Int>()
    val indiceBloqueado = ArrayList<Int>()

    for (c in clientesDaLista) {
        val conversas = doCliente[c.id].orEmpty()
        val estatica = pessoaClienteEstatica(c, conversas, collator, zone)
        val idx = todasEstaticas.size
        todasEstaticas += estatica
        indiceCliente += idx
        if (estatica.bloqueado) indiceBloqueado += idx
    }

    for (b in semCadastroVisiveis) {
        val estatica = pessoaSemCadastroEstatica(
            binding = b,
            clienteProvisorio = b.clientId?.let { id -> clientePorId[id] }?.takeIf { c -> c.ehProvisorioDoRobo() },
            marcadorAbsorvido = marcadorDaConversa[b.conversationId],
            collator = collator,
            zone = zone,
        )
        val idx = todasEstaticas.size
        todasEstaticas += estatica
        if (estatica.bloqueado) {
            indiceBloqueado += idx
        } else {
            indiceSemCadastroAtivo += idx
        }
    }

    val todosClientesIndices = indiceCliente
        .sortedWith { a, b -> comparadorEstaticaPorNome.compare(todasEstaticas[a], todasEstaticas[b]) }
        .toIntArray()
    val queEscreveramIndices = indiceSemCadastroAtivo
        .sortedWith { a, b ->
            val pa = todasEstaticas[a]
            val pb = todasEstaticas[b]
            pb.lastSeenAt.compareTo(pa.lastSeenAt).takeIf { it != 0 }
                ?: comparadorEstaticaPorNome.compare(pa, pb)
        }
        .toIntArray()
    val bloqueadosIndices = indiceBloqueado
        .sortedWith { a, b ->
            val pa = todasEstaticas[a]
            val pb = todasEstaticas[b]
            val la = if (pa.nomeTemLetra) 0 else 1
            val lb = if (pb.nomeTemLetra) 0 else 1
            (la - lb).takeIf { it != 0 }
                ?: comparadorEstaticaPorNome.compare(pa, pb)
        }
        .toIntArray()

    val cadastrados = clientesDaLista.size
    return IndiceClientes(
        cadastrados = cadastrados,
        cadastradosTexto = ClientesTextos.cadastrados(cadastrados),
        totalBloqueados = bloqueadosIndices.size,
        erro = erro,
        conversasCarregando = semSessaoLida,
        zone = zone,
        bindings = bindings,
        sessaoPorConversa = sessaoPorConversa,
        compartilhados = compartilhados,
        confirmedByClient = confirmedByClient,
        todasEstaticas = todasEstaticas,
        todosClientesIndices = todosClientesIndices,
        queEscreveramIndices = queEscreveramIndices,
        bloqueadosIndices = bloqueadosIndices,
    )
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
): ClientesBase = prepararIndiceClientes(
    clients = clients,
    bindings = bindings,
    sessions = sessions,
    appointments = appointments,
    zone = zone,
    erro = erro,
    conversasCarregando = conversasCarregando,
).paraInstante(now)

/** Atalho conveniente para chamadas únicas; a tela reusa [prepararIndiceClientes] para filtrar, buscar e atualizar o relógio sem recomputar tudo. */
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

private fun ultimoConfirmadoAntesDe(confirmados: List<AppointmentEntity>?, now: Long): Long? {
    if (confirmados.isNullOrEmpty()) return null
    var anterior: Long? = null
    for (a in confirmados) {
        val start = a.startsAtEpochMs
        if (start < now && (anterior == null || start > anterior)) anterior = start
    }
    return anterior
}

private fun pessoaClienteEstatica(
    cliente: ClientEntity,
    conversas: List<MessagingBindingEntity>,
    collator: Collator,
    zone: ZoneId,
): PessoaEstatica {
    val ativas = conversas.filter { !it.blocked }
    val estadoFixo: ConversaEstado?
    val bloqueado: Boolean
    var marcador = false
    when {
        conversas.isEmpty() -> {
            estadoFixo = ConversaEstado.AindaNaoEscreveu
            bloqueado = false
        }
        ativas.isEmpty() -> {
            // Todas bloqueadas: se alguma é conversa de verdade, "Bloqueado"; só marcadores, "Bloqueado sem escrever".
            marcador = conversas.all { isContactPreBlock(it) }
            estadoFixo = if (marcador) ConversaEstado.BloqueadoSemEscrever else ConversaEstado.Bloqueado
            bloqueado = true
        }
        else -> {
            estadoFixo = null
            bloqueado = false
        }
    }
    val ids = ativas.map { it.conversationId } + conversas.filter { it.blocked }.map { it.conversationId }
    val telefone = formatPhone(cliente.phone)
    val maisRecente = ativas.maxOfOrNull { it.lastSeenAt } ?: 0L
    val diaHora = decomporInstante(maisRecente, zone)
    val nome = sanitizarNomeCliente(cliente.name)
    val busca = conversas.mapNotNull { rotuloVisivelDoWhatsApp(it.displayLabel) }
    return PessoaEstatica(
        chave = "c:${cliente.id}",
        clientId = cliente.id,
        conversationIds = ids,
        nome = nome,
        nomeCollationKey = collator.getCollationKey(nome),
        nomeTemLetra = hasSearchTextLetter(nome),
        naoECliente = false,
        bloqueado = bloqueado,
        marcador = marcador,
        iniciais = nameInitials(nome),
        basicoFixo = telefone.ifEmpty { origemTexto(cliente.source) },
        lastSeenAt = maisRecente,
        ultimaConversaDia = diaHora?.first,
        ultimaConversaHora = diaHora?.second,
        buscaNormalizada = busca.map(::normalizeSearchText),
        buscaPhoneKeys = busca.map(::preparePhoneSearchKey),
        clienteNomeNormalizado = normalizeSearchText(nome),
        clienteTelefoneNormalizado = normalizeSearchText(cliente.phone),
        clienteTelefoneKey = preparePhoneSearchKey(cliente.phone),
        ativas = ativas,
        estadoFixo = estadoFixo,
        bindingNaoCliente = null,
    )
}

private fun pessoaSemCadastroEstatica(
    binding: MessagingBindingEntity,
    clienteProvisorio: ClientEntity?,
    marcadorAbsorvido: MessagingBindingEntity?,
    collator: Collator,
    zone: ZoneId,
): PessoaEstatica {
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
    // O que a tela mostra ("Contato"), nunca o rótulo cru "wa:…": buscar pelo código técnico acharia quem a tela não nomeia.
    // Quando há cadastro provisório do robô vinculado, inclui nome e telefone dele para que "Usar esse cliente" ache a linha.
    val busca = (listOf(nome) + extrasProvisorio).distinct()
    val diaHora = decomporInstante(binding.lastSeenAt, zone)
    return PessoaEstatica(
        chave = "w:${binding.conversationId}",
        clientId = null,
        conversationIds = ids,
        nome = nome,
        nomeCollationKey = collator.getCollationKey(nome),
        nomeTemLetra = hasSearchTextLetter(nome),
        naoECliente = true,
        bloqueado = binding.blocked,
        marcador = marcador,
        // O marcador tem nome (o do contato): vira avatar com iniciais. Quem escreveu e não é cliente: ícone de pessoa.
        iniciais = if (marcador) nameInitials(nome) else null,
        basicoFixo = if (marcador) ClientesTextos.ORIGEM_CONTATOS else null,
        lastSeenAt = binding.lastSeenAt,
        ultimaConversaDia = diaHora?.first,
        ultimaConversaHora = diaHora?.second,
        buscaNormalizada = busca.map(::normalizeSearchText),
        buscaPhoneKeys = busca.map(::preparePhoneSearchKey),
        clienteNomeNormalizado = null,
        clienteTelefoneNormalizado = null,
        clienteTelefoneKey = null,
        ativas = emptyList(),
        estadoFixo = null,
        bindingNaoCliente = binding,
    )
}

/** Nome para a conversa cujo rótulo veio vazio ou técnico ("wa:…"): nunca deixa o código aparecer na tela. */
private const val CONTATO_SEM_NOME = "Contato"

/** Nome de fallback para cadastro de cliente com nome só invisível/controle ou técnico ("wa:…"). */
private const val CLIENTE_SEM_NOME = "Cliente"

private fun sanitizarNomeCliente(raw: String): String =
    contactDisplayName(raw).takeIf(::isReadableDisplayName) ?: CLIENTE_SEM_NOME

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
            // Sem cadastro, o estado especial ("Pediu o barbeiro") não esconde quando a pessoa escreveu.
            terceira = basico.takeIf { naoECliente && selo != null }
            data = if (naoECliente) null else dataVisita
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
            // Aqui os dois se misturam: quem escreveu sem ser cliente diz isso.
            segunda = if (naoECliente && !marcador) ClientesTextos.semCadastro(basico) else basico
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

private fun decomporInstante(epochMs: Long, zone: ZoneId): Pair<LocalDate, String>? {
    if (epochMs <= 0L) return null
    val zoned = Instant.ofEpochMilli(epochMs).atZone(zone)
    return zoned.toLocalDate() to zoned.toLocalTime().format(HORA_CURTA_FORMATTER)
}

/** À direita da linha de conversa: hora se foi hoje, "Ontem", ou "28 nov". Nulo sem hora válida (marcador). */
private fun dataDaConversaPrecomputada(dia: LocalDate?, hora: String?, hoje: LocalDate): String? {
    if (dia == null || hora == null) return null
    return when (dia) {
        hoje -> hora
        hoje.minusDays(1) -> ONTEM
        else -> formatShortDayMonth(dia, hoje.year)
    }
}

private fun quandoEscreveuComDiaPrecomputado(epochMs: Long, now: Long, dia: LocalDate?, hoje: LocalDate): String {
    // Conversa de verdade sempre tem hora; sem ela (dado antigo), não inventa um horário.
    if (epochMs <= 0L || dia == null) return "antes"
    if (now <= epochMs) return "agora"
    val diff = now - epochMs
    // Relógio adiantado (mensagem "do futuro") conta como agora.
    if (diff < MINUTO_MS) return "agora"
    if (diff < HORA_MS) return "há ${diff / MINUTO_MS} min"
    return when (dia) {
        hoje -> "há ${diff / HORA_MS} h"
        hoje.minusDays(1) -> "ontem"
        else -> formatShortDayMonth(dia, hoje.year)
    }
}

/** "agora", "há 5 min", "há 2 h", "ontem" ou "28 nov" (ou "antes", se a conversa não tem hora): completa "Escreveu …". */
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
        else -> formatShortDayMonth(dia, hoje.year)
    }
}
