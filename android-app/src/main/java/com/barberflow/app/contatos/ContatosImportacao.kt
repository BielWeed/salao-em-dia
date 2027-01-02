package com.barberflow.app.contatos

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.room.withTransaction
import com.barberflow.app.barbearia.hasCompletePhoneKey
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.FotoBloqueio
import com.barberflow.app.clientesconversas.ResultadoRemocao
import com.barberflow.app.clientesconversas.ehProvisorioDoRobo
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.messaging.runCommittedTransaction
import com.barberflow.app.messaging.safeTake
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** Por que um contato escolhido (ou um telefone a completar) ficou de fora. Nunca é erro: a tela de resultado diz qual foi. */
internal enum class MotivoPulo {
    /** O telefone do contato já é o de um cliente (ou o contato já virou cliente nesta importação). */
    JA_E_CLIENTE,

    /** Já está bloqueado antes de escrever: nem Cliente nem Bloquear se aplicam. */
    TEM_MARCADOR,

    /** A conversa dele está bloqueada pelo dono: marcar Cliente não desbloqueia ninguém em silêncio. */
    CONVERSA_BLOQUEADA,

    /** Bloquear pelo nome pegaria mais de uma pessoa. */
    NOME_REPETIDO,

    /** O nome não serve para reconhecer ninguém (só número, "~", vazio): o bloqueio não pegaria. */
    NOME_NAO_SERVE,

    /** O telefone do contato não é um telefone que o cadastro de cliente aceita. */
    TELEFONE_INVALIDO,

    /** Completar telefone de contato com dois ou mais números: com dúvida, nunca liga. */
    DOIS_NUMEROS,

    /** Outro contato do mesmo cliente já completou o telefone (só um por cliente). */
    MESMO_CLIENTE,

    /** O contato mudou (ou sumiu) nos contatos do celular desde que a lista foi lida. */
    MUDOU,
}

/** O que aconteceu com a conversa de quem virou cliente novo. */
internal enum class ConversaDoNovo { NAO_ESCREVEU, LIGADA, NAO_LIGADA }

/** Uma linha da tela de resultado (10). */
internal sealed interface LinhaImportacao {
    val nome: String

    data class ClienteNovo(
        override val nome: String,
        val clientId: String,
        val conversa: ConversaDoNovo,
        val conversaNoWhatsApp: String? = null,
    ) : LinhaImportacao
    data class TelefoneCompletado(
        override val nome: String,
        val clientId: String,
        val telefone: String,
        val nomeCliente: String? = null,
    ) : LinhaImportacao

    /**
     * [jaEstava]: já estava bloqueado antes desta importação (o desfazer não o desbloqueia).
     * [outrosQueEscreveram]: outros contatos da agenda com número em comum que já têm conversa real aberta (o bloqueio pelo nome não a alcança).
     */
    data class Bloqueado(
        override val nome: String,
        val jaEstava: Boolean,
        val outrosQueEscreveram: List<String> = emptyList(),
    ) : LinhaImportacao
    data class Pulado(override val nome: String, val motivo: MotivoPulo, val nomeCliente: String? = null) : LinhaImportacao
}

/**
 * Quantas manutenções do banco (restaurar cópia, apagar dados) já terminaram neste processo, contadas pelo mesmo gancho que o
 * robô usa ([DataMaintenanceLock.addMaintenanceHook]: roda quando a manutenção acaba, e não roda se ela falhou antes de gravar).
 * Quem guarda o número de ANTES e vê outro DEPOIS sabe que o banco que escolheu (ou que o recibo descreve) não é mais o de agora.
 */
internal object ManutencoesTerminadas {
    private val total = AtomicInteger(0)

    init {
        DataMaintenanceLock.addMaintenanceHook { total.incrementAndGet() }
    }

    fun contar(): Int = total.get()
}

/**
 * Um cliente como a importação o gravou: o desfazer só o remove se ele ainda estiver assim. [antes]: o cadastro provisório do robô que a
 * importação confirmou (nulo: o cliente nasceu nela), com os ids dos [horariosAntes] horários que já existiam antes da importação.
 */
internal class ClienteGravado(val cliente: ClientEntity, val antes: ClientEntity? = null, val horariosAntes: Set<String> = emptySet())
internal class TelefoneGravado(val clientId: String, val telefone: String)
/** Marcador gravado na importação. [umNumeroSo]: o contato só tem um número, então apagar o marcador não solta "o outro número". */
internal class MarcadorGravado(val id: String, val nomeContato: String, val umNumeroSo: Boolean)
internal class BloqueioGravado(val nomeContato: String, val foto: FotoBloqueio)
/** Marcador já existente cuja hora `marcado:` esta importação renovou: o Desfazer devolve [antesEm] (ou apaga) se ainda for [gravadoEm]. */
internal class MarcadorRenovado(val id: String, val antesEm: Long?, val gravadoEm: Long)
/** Marca `junto:` criada por esta importação: o Desfazer só a apaga se continuar com [gravadoEm], preservando as anteriores. */
internal class JuntoGravado(val marcadorId: String, val conversaId: String, val gravadoEm: Long)

/**
 * O que a importação fez, para a tela de resultado e para o Desfazer. Vive SÓ em memória (a foto de quem foi bloqueado
 * nunca vai para o disco): quem fecha o app perde o Desfazer, e isso é o certo. Quem monta a tela guarda o recibo onde ele
 * sobreviva à rotação (um holder fora da tela); aqui nada é gravado.
 */
internal class ReciboImportacao internal constructor(
    val linhas: List<LinhaImportacao>,
    internal val clientes: List<ClienteGravado> = emptyList(),
    internal val telefones: List<TelefoneGravado> = emptyList(),
    internal val marcadores: List<MarcadorGravado> = emptyList(),
    internal val bloqueios: List<BloqueioGravado> = emptyList(),
    internal val jaBloqueadasAoGravar: Set<String> = emptySet(),
    internal val jaBloqueadasAlcancadas: Map<String, Set<String>> = emptyMap(),
    internal val marcadoresRenovados: List<MarcadorRenovado> = emptyList(),
    internal val juntosCriados: List<JuntoGravado> = emptyList(),
) {
    val clientesNovos: Int get() = linhas.count { it is LinhaImportacao.ClienteNovo }
    val telefonesCompletados: Int get() = linhas.count { it is LinhaImportacao.TelefoneCompletado }
    val bloqueados: Int get() = linhas.count { it is LinhaImportacao.Bloqueado }
    val pulados: Int get() = linhas.count { it is LinhaImportacao.Pulado }

    /**
     * Preenchido quando o Desfazer deu certo: a tela volta a mostrar o que foi desfeito, mesmo depois de girar. É estado do Compose
     * porque um giro no meio da gravação monta a tela nova ANTES de o Desfazer acabar: ela precisa ficar sabendo.
     */
    internal var desfeito: ResultadoDesfazer.Desfeito? by mutableStateOf(null)

    /** O Desfazer confirmado está rodando: girar não libera os botões nem deixa rodar uma segunda vez. */
    internal var desfazendo: Boolean by mutableStateOf(false)

    /** O último Desfazer confirmado falhou (nada mudou). Mora aqui para a tela que nasceu com um giro no meio também contar isso. */
    internal var desfazerFalhou: Boolean by mutableStateOf(false)

    /** A pergunta do Desfazer estava aberta: girar não a fecha. Mora no recibo para morrer com ele e nunca abrir em outra importação. */
    internal var perguntaAberta = false

    /** Quantas manutenções do banco tinham terminado quando o recibo nasceu (dentro da transação que gravou): o desfazer só vale no mesmo banco. */
    internal val manutencoesAoGravar: Int = ManutencoesTerminadas.contar()
}

/** O que o Desfazer faz (ou fez): quem sai, quem é desbloqueado e quem fica. Nomes como o dono os vê. */
internal data class EfeitoDesfazer(
    /** Clientes que saem de Clientes (nunca tiveram horário nem conversa e não foram mexidos). */
    val saem: List<String>,
    /** Contatos que voltam a receber resposta do robô. */
    val desbloqueados: List<String>,
    /** Clientes que ficam (têm horário ou conversa) e só perdem o telefone que veio dos contatos. */
    val continuamSemTelefone: List<String>,
    /** Clientes que o dono mexeu depois da importação (sem horário nem conversa: o que foi mexido; com eles: o telefone): ficam como estão. */
    val ficamComoEstao: List<String>,
    /** Bloqueios que o desfazer não tocou porque a conversa mudou (ou o marcador não é mais deste contato). */
    val seguemBloqueados: List<String>,
    /** Quem só tinha escrito e a importação fez cliente: volta a ser só a conversa, como antes. */
    val deixamDeSerCliente: List<String> = emptyList(),
    /** Quem só tinha escrito, a importação fez cliente e marcou horário depois: deixa de ser cliente, mas a conversa e o horário continuam. */
    val deixamDeSerClienteComHorario: List<String> = emptyList(),
    /** Contatos em que parte foi desbloqueada (uma conversa voltou ou o marcador sumiu), mas outra conversa segue bloqueada. */
    val desbloqueadosEmParte: List<String> = emptyList(),
)

internal sealed interface ResultadoDesfazer {
    data class Desfeito(val efeito: EfeitoDesfazer) : ResultadoDesfazer

    /** Outra gravação ou outro desfazer está rodando: nada foi feito. */
    object EmAndamento : ResultadoDesfazer

    /** O banco recusou: NADA foi alterado e dá para tentar de novo. */
    object Falhou : ResultadoDesfazer
}

internal sealed interface ResultadoGravacao {
    data class Gravado(val recibo: ReciboImportacao) : ResultadoGravacao

    /** Já há uma gravação rodando (o segundo toque em Salvar): nada foi feito, e quem chamou ignora. */
    object EmAndamento : ResultadoGravacao

    /** A permissão de contatos foi tirada: nada foi lido nem gravado. */
    object SemPermissao : ResultadoGravacao

    /** Os contatos não responderam ou o banco recusou: NADA foi gravado. */
    object Falhou : ResultadoGravacao
}

private const val NOME_MAX = 120

/** O que o desfazer fez com UM bloqueio: voltou, continua bloqueado (a conversa mudou) ou não havia nada a fazer. */
private enum class Desfecho { VOLTOU, SEGUE, NADA }

/** Nomes de contatos que a importação bloqueou e que caem no mesmo cliente ou compartilham conversa: decidem juntos (F2). */
private class GrupoDeNomes(
    val nomes: MutableList<String> = ArrayList(),
    val clientes: MutableSet<String> = HashSet(),
    val conversas: MutableSet<String> = HashSet(),
)

/** Provisório achado pelo número em outro contato da agenda, com o nome como ele aparece no WhatsApp. */
private class ProvisorioDeOutro(val cliente: ClientEntity, val nomeContato: String)

/** Conversas alcançadas pelo bloqueio de um contato, separadas pelo jeito como casaram (nome ou telefone). */
private class ConversasAlcancadas(
    val peloNome: List<MessagingBindingEntity>,
    val peloTelefone: List<MessagingBindingEntity>,
) {
    val todas: List<MessagingBindingEntity> =
        if (peloTelefone.isEmpty()) peloNome
        else (peloNome + peloTelefone).distinctBy { it.conversationId }.sortedBy { it.conversationId }
}

/**
 * Salva o que a lista "Contatos do celular" escolheu ([ContatosEscolhas]) e desfaz a importação (T13). Nenhuma tabela nem coluna
 * nova: só `clients`, `messaging_bindings` e o codec de `clients.source` ([origemTrazidaDoContato]).
 *
 * **Uma transação só.** Cada gravação lê o banco DE NOVO lá dentro (o dono ou o robô podem ter mexido desde que a lista foi
 * montada) e refaz o reconhecimento dos contatos com a agenda lida na hora. A escolha só vale se o contato ainda existe, com o
 * mesmo nome, e o número escolhido ainda está nele (pelo TEXTO do número, nunca pela posição). Falha no meio volta tudo atrás.
 * O aviso do celular ("pediu o barbeiro") de quem foi bloqueado ou religado sai DEPOIS de a transação valer.
 *
 * O que cada escolha faz:
 * - **Cliente:** cria o cliente com origem "contatos" e a chave do contato (é só por ela que a T14 o renomeia), telefone do
 *   contato e `nameConfirmed = true` (o robô não pergunta o nome). O nome pendente (o que o robô casa na 1ª mensagem) só
 *   existe se o contato nunca conversou, o nome é único na agenda, serve para reconhecer alguém e nenhum outro cliente
 *   trazido dos contatos já o espera. Quem só tem o cadastro provisório do robô é CONFIRMADO nele mesmo (mesmo id), e nada mais muda:
 *   horário, conversa e pedido do barbeiro ficam. Outro "já conversou": a conversa é religada ao novo cliente só se for UMA conversa, sem
 *   cliente, e o nome for único; senão o cliente nasce e a conversa fica onde está. Conversa BLOQUEADA pelo dono: o contato
 *   NÃO vira cliente (desbloquear em silêncio soltaria o robô para quem o dono calou, e criar o cliente sem desbloquear
 *   deixaria um cliente com o robô calado); a tela de resultado diz o motivo.
 * - **Telefone completado (D7):** só se o contato tem UM número, o telefone é válido e o cliente continua sem telefone. Dois
 *   contatos de nomes diferentes para o mesmo cliente: vale UM só, o do nome que vem primeiro na ordem alfabética (chave do
 *   nome, depois a chave do contato), qualquer que seja a ordem da lista. O cliente continua "cadastrado pelo robô".
 * - **Bloquear:** bloqueia TODAS as conversas de verdade com o nome do contato (cada uma com a foto, na mesma transação do
 *   bloqueio), ou, se nenhuma existe, grava o marcador (semente = a chave do contato). Nome repetido, nome que não serve e
 *   contato que já tem marcador ficam de fora.
 *
 * **Repetir é seguro**: a segunda gravação reconhece o que a primeira fez (cliente com o telefone, marcador, conversa já
 * bloqueada) e não cria nada. E o segundo toque DURANTE a gravação volta [ResultadoGravacao.EmAndamento] sem fazer nada.
 * Quem monta a tela deve guardar UMA instância desta classe (a trava é por instância) e ignorar o resultado `EmAndamento`.
 *
 * Tudo roda em [io]; cancelamento é relançado e a trava solta. Cancelar no meio da transação nunca deixa a gravação pela metade:
 * ou ela vale inteira ou não vale (o Room não suspende dentro da transação, então qual das duas depende de quando o
 * cancelamento é visto).
 */
internal class ContatosImportacao(
    private val db: AppDatabase,
    private val fonte: ContatosFonte,
    private val agora: () -> Long = System::currentTimeMillis,
    private val novoId: () -> String = { UUID.randomUUID().toString() },
    private val onLeftWaiting: (String) -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onCancelledConfirmations: suspend (clientId: String?, confirmations: List<OutboxEntity>) -> Unit = { _, _ -> },
) {
    private val trava = Mutex()
    private val dao get() = db.dao()
    private val clientes get() = db.clientesDao()

    /** As ações de dados de sempre, SEM aviso: o aviso do celular é daqui, depois de a transação valer. */
    private val acoes = ClientesAcoes(db)

    suspend fun gravar(escolhas: ContatosEscolhas): ResultadoGravacao {
        if (!trava.tryLock()) return ResultadoGravacao.EmAndamento
        // O número de manutenções do momento do toque: se outro for visto na hora de escrever, as escolhas eram de outro banco.
        val manutencoesNoToque = ManutencoesTerminadas.contar()
        try {
            return withContext(io) { gravarComTrava(escolhas, manutencoesNoToque) }
        } finally {
            trava.unlock()
        }
    }

    private suspend fun gravarComTrava(escolhas: ContatosEscolhas, manutencoesNoToque: Int): ResultadoGravacao {
        if (escolhas.escolhas.isEmpty() && escolhas.completarTelefone.isEmpty()) return ResultadoGravacao.Gravado(ReciboImportacao(emptyList()))
        val lidos = when (val leitura = fonte.ler()) {
            is LeituraContatos.Lidos -> leitura
            LeituraContatos.SemPermissao -> return ResultadoGravacao.SemPermissao
            LeituraContatos.Falhou -> return ResultadoGravacao.Falhou
        }
        return try {
            val gravacao = Gravacao(escolhas, lidos.contatos, lidos.truncado, agora())
            // Mesma exclusão do robô: com restaurar cópia ou apagar dados em andamento nada se grava, e a manutenção que chegar
            // no meio espera esta transação acabar. Uma que JÁ terminou depois do toque também aborta: a transação volta atrás.
            val recibo = DataMaintenanceLock.withProcessingIfIdle {
                // Gravou: os avisos externos concluem mesmo se a tela fechar no meio da gravação.
                db.runCommittedTransaction(
                    needsPostCommit = { gravacao.avisos.isNotEmpty() || gravacao.confirmacoesCanceladas.isNotEmpty() },
                    postCommit = {
                        avisarOCelular(gravacao.avisos)
                        avisarConfirmacoesCanceladas(gravacao.confirmacoesCanceladas)
                    },
                ) {
                    check(ManutencoesTerminadas.contar() == manutencoesNoToque) { "os dados foram trocados depois do toque" }
                    gravacao.executar()
                }
            }
            if (recibo == null) {
                ResultadoGravacao.Falhou
            } else {
                ResultadoGravacao.Gravado(recibo)
            }
        } catch (cancelado: CancellationException) {
            throw cancelado
        } catch (_: RuntimeException) {
            ResultadoGravacao.Falhou
        }
    }

    /**
     * Tira do celular o aviso de "pediu o barbeiro" de quem foi bloqueado ou religado. Roda DEPOIS de a transação valer: o que
     * está gravado não volta atrás por causa de um aviso, então um erro aqui (o celular recusou, o serviço caiu) nunca vira
     * [ResultadoGravacao.Falhou] e não impede o aviso das outras conversas (H4).
     */
    private fun avisarOCelular(ids: List<String>) {
        for (id in ids) {
            try {
                onLeftWaiting(id)
            } catch (cancelado: CancellationException) {
                throw cancelado
            } catch (_: RuntimeException) {
                // Melhor esforço: o aviso que sobrar na bandeja some quando a dona abrir a conversa.
            }
        }
    }

    private suspend fun avisarConfirmacoesCanceladas(itens: List<Pair<String?, List<OutboxEntity>>>) {
        for ((clientId, confirmations) in itens) {
            try {
                onCancelledConfirmations(clientId, confirmations)
            } catch (cancelado: CancellationException) {
                throw cancelado
            } catch (_: RuntimeException) {
                // Melhor esforço: o que já foi gravado no banco não volta atrás por falha no aviso.
            }
        }
    }

    /** A chave de um nome como ele fica GUARDADO (limpo e cortado em 120), para comparar com rótulos e origens gravadas. */
    private fun chaveGravada(nome: String): String = contactNameKey120(nome)

    /** Chave legada (corta antes de limpar marcas invisíveis) só para detectar `nomeNoWhatsApp` gravado antes da 0.5.90. */
    private fun chaveLegada(nome: String): String = contactNameKey(nomeParaOrigem(nome) ?: nome)

    /** O rótulo como o marcador de bloqueio é GRAVADO: o nome limpo e cortado em 120 sem partir par substituto. */
    private fun rotuloGravado(nome: String): String = safeTake(contactDisplayName(nome), NOME_MAX)

    /**
     * As chaves pelas quais o marcador de um contato pode ser reconhecido de volta: a do nome inteiro (a conversa que o robô cria
     * quando a pessoa escreve), a do rótulo cortado que ficou gravado (H7: comparar só com o nome inteiro nunca achava o marcador
     * de um nome com mais de 120 caracteres, e o desfazer o deixava no lugar) e a chave canônica de 120 chars.
     */
    private fun chavesDoMarcador(nome: String): Set<String> =
        setOf(contactNameKey(nome), contactNameKey(rotuloGravado(nome)), chaveGravada(nome))

    private inner class Gravacao(
        private val escolhas: ContatosEscolhas,
        private val contatos: List<ContatoCelular>,
        private val agendaTruncada: Boolean,
        private val agoraMs: Long,
    ) {
        val avisos = ArrayList<String>()
        val confirmacoesCanceladas = ArrayList<Pair<String?, List<OutboxEntity>>>()
        /** Ações desta gravação: só coletam na memória; os avisos externos saem depois de a transação valer. */
        private val acoesGravacao = ClientesAcoes(
            db,
            onCancelledConfirmations = { clientId, confirmations ->
                confirmacoesCanceladas += clientId to confirmations
            },
        )
        private val linhasClientes = ArrayList<LinhaImportacao>()
        private val linhasTelefones = ArrayList<LinhaImportacao>()
        private val linhasBloqueios = ArrayList<LinhaImportacao.Bloqueado>()
        private val linhasPulos = ArrayList<LinhaImportacao>()
        private val criados = ArrayList<ClienteGravado>()
        private val completados = ArrayList<TelefoneGravado>()
        private val marcadores = ArrayList<MarcadorGravado>()
        private val marcadoresRenovados = LinkedHashMap<String, MarcadorRenovado>()
        private val juntosCriados = ArrayList<JuntoGravado>()
        private val bloqueios = ArrayList<BloqueioGravado>()
        /** Fotos das conversas bloqueadas nesta importação: contatos que alcançam o mesmo telefone compartilham a foto. */
        private val fotosPorConversa = HashMap<String, FotoBloqueio>()
        private val jaBloqueadasPorNome = HashMap<String, Set<String>>()
        /** Ids de todas as conversas reais que já estavam bloqueadas no início da importação. */
        private lateinit var jaBloqueadasNoInicio: Set<String>
        /** Bloqueios feitos nesta importação (posição em [linhasBloqueios] e o contato): conferidos no fim de [executar]. */
        private val bloqueiosFeitos = ArrayList<Pair<Int, ContatoCelular>>()
        /** Nomes (chave) já bloqueados nesta importação: dois contatos da mesma pessoa (mesmo nome e número) bloqueiam uma vez só. */
        private val nomesBloqueados = HashSet<String>()

        /**
         * Os números que ESTA gravação já deu a alguém: um contato que traz o mesmo telefone não vira outro cliente. Guarda todas as
         * formas do [NumeroContato] e não só o texto, para comparar como [mesmoTelefone] (com e sem +55, "015" da operadora, o
         * número internacional que o celular sabe), igual a como os contatos repetidos são juntados na leitura; o índice evita
         * varrer a lista inteira a cada contato, que gastava tempo ao quadrado com o número de marcados.
         */
        private val telefonesGravados = TelefonesVistos()

        private fun jaGravado(numero: NumeroContato): Boolean = telefonesGravados.contem(numero)

        // Os mesmos nomes são comparados milhares de vezes numa importação grande, com a trava que o robô também usa: cada texto
        // é normalizado uma vez só. São funções puras do texto, então guardar a resposta não muda nenhum resultado.
        private val chavesPorNome = HashMap<String, String>()
        private val chavesGravadasPorNome = HashMap<String, String>()
        private val nomesQueServem = HashMap<String, Boolean>()
        private val origensPorTexto = HashMap<String?, OrigemCliente>()
        private fun contactNameKey(raw: String): String = chavesPorNome.getOrPut(raw) { com.barberflow.app.contatos.contactNameKey(raw) }
        private fun chaveGravada(nome: String): String = chavesGravadasPorNome.getOrPut(nome) { this@ContatosImportacao.chaveGravada(nome) }
        private fun isMatchableLabel(raw: String): Boolean = nomesQueServem.getOrPut(raw) { com.barberflow.app.contatos.isMatchableLabel(raw) }
        private fun decodeOrigem(source: String?): OrigemCliente = origensPorTexto.getOrPut(source) { com.barberflow.app.contatos.decodeOrigem(source) }

        private lateinit var todosClientes: MutableList<ClientEntity>
        private val clienteIndicePorId = HashMap<String, Int>()
        private fun clientePorId(id: String): ClientEntity? = clienteIndicePorId[id]?.let { todosClientes[it] }
        private val nomesPendentes = HashSet<String>()
        private lateinit var conversas: List<MessagingBindingEntity>
        private val conversaPorId = HashMap<String, MessagingBindingEntity>()
        private val clientesComConversaBloqueada = HashSet<String>()
        /** Conversas reais (não marcadores) com nome utilizável, agrupadas pela chave do nome e ordenadas por id. */
        private lateinit var conversasReaisPorNome: Map<String, List<MessagingBindingEntity>>
        /** Marcadores de pré-bloqueio agrupados pela chave do nome do rótulo. */
        private lateinit var marcadoresPorNome: HashMap<String, MutableList<MessagingBindingEntity>>
        /** Marcadores de pré-bloqueio agrupados por [contactNameKey] do rótulo (preserva lookup exato de `junto:`). */
        private lateinit var marcadoresPorContactNameKey: HashMap<String, MutableList<MessagingBindingEntity>>
        /** Conversas reais (não marcadores) cujo rótulo tem cara de telefone com DDD, indexadas por id. */
        private lateinit var conversasPorTelefonePorId: Map<String, NumeroContato>
        /** Mesmas conversas indexadas pelos 8 últimos dígitos de `phoneComparisonKey`, ordenadas por id. */
        private lateinit var conversasPorTelefonePorSufixo: Map<String, List<Pair<MessagingBindingEntity, NumeroContato>>>
        private lateinit var porChave: Map<String, List<ContatoReconhecido>>
        /** `contactId`s pedidos por `LOOKUP_KEY` nesta execução (evita que um pedido sumido consuma o sobrevivente em `candidatos.size == 1`). */
        private lateinit var idsPedidosPorChave: Map<String, Set<Long>>

        /** Os contatos com conversa de verdade (e, entre eles, os números de quem tem provisório; ver [provisorioDoMesmoTelefone]). */
        private lateinit var comConversa: List<ContatoReconhecido>
        private val telefonesComProvisorio = TelefonesVistos()
        /** Contatos válidos marcados (Cliente ou Bloquear) nesta importação, únicos pela identidade (chave, contactId). */
        private val contatosMarcados = ArrayList<ContatoCelular>()
        /** Índices em [contatosMarcados] por últimos 8 dígitos (formas com DDD de quem tem DDD). */
        private val marcadosComDddPorSufixo = HashMap<String, ArrayList<Int>>()
        /** Índices em [contatosMarcados] por últimos 8 dígitos (todas as formas de quem não tem DDD). */
        private val marcadosSemDddPorSufixo = HashMap<String, ArrayList<Int>>()
        private val cacheSemConflitoNosMarcados = HashMap<List<String>, Boolean>()
        /** Identidades (chave, contactId) dos contatos marcados Bloquear (e válidos na leitura de agora) nesta importação. */
        private val chavesParaBloquear = HashSet<Pair<String, Long>>()
        /** Conversas ligadas a um cliente novo nesta importação: não entram na exceção de bloqueio por conversa própria. */
        private val conversasLigadas = HashSet<String>()
        /** Nomes que viraram cliente nesta importação: Bloquear no outro contato da mesma pessoa não vence o Cliente. */
        private val nomesQueViraramCliente = HashSet<String>()

        suspend fun executar(): ReciboImportacao {
            confirmacoesCanceladas.clear()
            todosClientes = clientes.allClients().toMutableList()
            clienteIndicePorId.clear()
            nomesPendentes.clear()
            for ((indice, cliente) in todosClientes.withIndex()) {
                clienteIndicePorId[cliente.id] = indice
                val origem = decodeOrigem(cliente.source) as? OrigemCliente.Contatos ?: continue
                origem.nomeNoWhatsApp?.let { nomesPendentes += chaveGravada(it) }
                origem.apelido?.let { nomesPendentes += chaveGravada(it) }
            }
            conversas = clientes.allMessagingBindings()
            conversaPorId.clear()
            clientesComConversaBloqueada.clear()
            val bloqueadasNoInicio = HashSet<String>()
            val reaisPorNome = HashMap<String, MutableList<MessagingBindingEntity>>()
            val marcadoresPorNomeMut = HashMap<String, MutableList<MessagingBindingEntity>>()
            val marcadoresPorChaveCompleta = HashMap<String, MutableList<MessagingBindingEntity>>()
            val porTelefone = ArrayList<Pair<MessagingBindingEntity, NumeroContato>>()
            for (conversa in conversas) {
                conversaPorId[conversa.conversationId] = conversa
                val donoId = conversa.clientId
                if (conversa.blocked && donoId != null) {
                    clientesComConversaBloqueada += donoId
                }
                if (isContactPreBlock(conversa)) {
                    marcadoresPorNomeMut.getOrPut(chaveGravada(conversa.displayLabel)) { ArrayList(1) } += conversa
                    marcadoresPorChaveCompleta.getOrPut(contactNameKey(conversa.displayLabel)) { ArrayList(1) } += conversa
                    continue
                }
                if (conversa.blocked) bloqueadasNoInicio += conversa.conversationId
                if (isMatchableLabel(conversa.displayLabel)) {
                    reaisPorNome.getOrPut(chaveGravada(conversa.displayLabel)) { ArrayList(1) } += conversa
                }
                val limpo = contactDisplayName(conversa.displayLabel)
                if (pareceRotuloDeTelefone(limpo)) {
                    val numero = NumeroContato(limpo, null, 0, null)
                    if (numero.temDdd()) porTelefone += conversa to numero
                }
            }
            for (listaPorNome in reaisPorNome.values) {
                if (listaPorNome.size > 1) listaPorNome.sortBy { it.conversationId }
            }
            porTelefone.sortBy { it.first.conversationId }
            val porTelefoneId = HashMap<String, NumeroContato>(porTelefone.size * 2)
            val porTelefoneSufixo = HashMap<String, MutableList<Pair<MessagingBindingEntity, NumeroContato>>>()
            for (par in porTelefone) {
                val (conversa, numero) = par
                porTelefoneId[conversa.conversationId] = numero
                if (hasCompletePhoneKey(numero.numero)) {
                    val key = phoneComparisonKey(numero.numero)
                    porTelefoneSufixo.getOrPut(key.takeLast(8)) { ArrayList(1) } += par
                }
            }
            jaBloqueadasNoInicio = bloqueadasNoInicio
            conversasReaisPorNome = reaisPorNome
            marcadoresPorNome = marcadoresPorNomeMut
            marcadoresPorContactNameKey = marcadoresPorChaveCompleta
            conversasPorTelefonePorId = porTelefoneId
            conversasPorTelefonePorSufixo = porTelefoneSufixo
            val lista = reconhecerContatos(contatos, todosClientes, conversas, agendaTruncada)
            porChave = lista.groupBy { it.chave }
            val idsPedidos = HashMap<String, MutableSet<Long>>()
            for (escolha in escolhas.escolhas) {
                idsPedidos.getOrPut(escolha.contato.chave) { HashSet(1) } += escolha.contato.contato.contactId
            }
            for (item in escolhas.completarTelefone) {
                idsPedidos.getOrPut(item.chave) { HashSet(1) } += item.contato.contactId
            }
            idsPedidosPorChave = idsPedidos
            comConversa = lista.filter { it.conversaId != null }
            for (item in comConversa) {
                if (item.provisorioId != null) item.contato.numeros.forEach { telefonesComProvisorio.adicionar(it) }
            }

            completarTelefones()
            // Quem vira Cliente é decidido ANTES de quem é bloqueado: o telefone de um cliente novo vence o Bloquear de outro
            // contato com o mesmo telefone, esteja ele antes ou depois na lista (F3), salvo quando o bloqueado tem provisório próprio.
            // Entre os clientes, a ordem é a de [vez].
            val ordenadas = escolhas.escolhas.map { it to vez(it) }.sortedBy { it.second }.map { it.first }
            val vistosBloquear = HashSet<Pair<String, Long>>()
            for (escolha in ordenadas) {
                val pedido = escolha.contato
                if (!vistosBloquear.add(pedido.chave to pedido.contato.contactId)) continue
                val atual = resolverAtual(pedido.contato) ?: continue
                if (contactNameKey(atual.contato.nome) != contactNameKey(pedido.contato.nome)) continue
                val indice = contatosMarcados.size
                contatosMarcados += atual.contato
                indexarContatoMarcado(indice, atual.contato)
                if (escolha.tipo == TipoEscolha.BLOQUEAR) chavesParaBloquear += atual.chave to atual.contato.contactId
            }
            val vistos = HashSet<Pair<String, Long>>()
            for (escolha in ordenadas) {
                val pedido = escolha.contato
                if (!vistos.add(pedido.chave to pedido.contato.contactId)) continue
                val nome = pedido.contato.nome
                val atual = resolverAtual(pedido.contato)
                // Contato que sumiu, que ficou ambíguo na colisão de chave (não dá para saber qual é) ou com outro nome: a lista é velha.
                if (atual == null || contactNameKey(atual.contato.nome) != contactNameKey(nome)) {
                    pular(nome, MotivoPulo.MUDOU)
                    continue
                }
                when (escolha.tipo) {
                    TipoEscolha.CLIENTE -> virarCliente(escolha, atual)
                    TipoEscolha.BLOQUEAR -> bloquear(atual)
                }
            }
            anotarOutrosQueEscreveram()
            return ReciboImportacao(
                linhas = linhasClientes + linhasTelefones + linhasBloqueios + linhasPulos,
                clientes = criados,
                telefones = completados,
                marcadores = marcadores,
                bloqueios = bloqueios,
                jaBloqueadasAoGravar = jaBloqueadasNoInicio,
                jaBloqueadasAlcancadas = jaBloqueadasPorNome,
                marcadoresRenovados = marcadoresRenovados.values.toList(),
                juntosCriados = juntosCriados,
            )
        }

        /**
         * Resolve o contato atual para [pedido] tolerando colisão de `LOOKUP_KEY`:
         * - com 1 candidato na chave, preserva a troca de `contactId` quando não há outro `contactId` pedido na mesma chave;
         * - com mais de 1 candidato, filtra por `contactId`, e em empate de `contactId` desempata por nome e números (se único).
         */
        private fun resolverAtual(pedido: ContatoCelular): ContatoReconhecido? {
            val candidatos = porChave[pedido.chave].orEmpty()
            return when {
                candidatos.isEmpty() -> null
                candidatos.size == 1 -> {
                    val unico = candidatos[0]
                    val idsPedidos = idsPedidosPorChave[pedido.chave].orEmpty()
                    if (unico.contato.contactId == pedido.contactId || idsPedidos.size <= 1) unico else null
                }
                else -> {
                    val porId = candidatos.filter { it.contato.contactId == pedido.contactId }
                    when {
                        porId.size == 1 -> porId[0]
                        porId.size > 1 -> {
                            val nomePedido = contactNameKey(pedido.nome)
                            porId.filter {
                                contactNameKey(it.contato.nome) == nomePedido && it.contato.numeros == pedido.numeros
                            }.singleOrNull()
                        }
                        else -> null
                    }
                }
            }
        }

        /**
         * A mesma pessoa salva duas vezes nos contatos, com o mesmo número, vira UM cliente: o primeiro a gravar, e o outro é pulado.
         * Por isso vai antes quem tem o cadastro provisório do robô (a conversa e os horários estão nele), depois quem já conversou
         * com conversa ligável ([conversaParaLigar]), e só então o resto. Dentro de cada grupo fica a ordem da lista.
         */
        private fun vez(escolha: EscolhaContato): Int {
            val atual = resolverAtual(escolha.contato.contato)
            return when {
                escolha.tipo != TipoEscolha.CLIENTE -> 3
                atual == null -> 2
                atual.provisorioId != null -> 0
                atual.reconhecimento is Reconhecimento.JaConversou && conversaParaLigar(atual) != null -> 1
                else -> 2
            }
        }

        private fun pular(nome: String, motivo: MotivoPulo, nomeCliente: String? = null) {
            linhasPulos += LinhaImportacao.Pulado(nome, motivo, nomeCliente)
        }

        private fun nomeDoClienteSeDiferente(clientId: String, nomeContato: String): String? =
            clientePorId(clientId)?.name?.trim()?.takeIf { it.isNotEmpty() && chaveGravada(it) != chaveGravada(nomeContato) }

        // ---- telefone completado (D7)

        private suspend fun completarTelefones() {
            // Só quem AINDA é "pelo WhatsApp" na leitura de agora; os outros já foram resolvidos por outra via e ficam calados.
            val candidatos = escolhas.completarTelefone
                .distinctBy { it.chave to it.contato.contactId }
                .mapNotNull { resolverAtual(it.contato) }
                .filter { it.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp }
                .sortedWith(compareBy({ contactNameKey(it.contato.nome) }, { it.chave }, { it.contato.contactId }))
            val porCliente = LinkedHashMap<String, MutableList<ContatoReconhecido>>()
            for (candidato in candidatos) {
                val clientId = (candidato.reconhecimento as Reconhecimento.JaEClientePeloWhatsApp).clientId
                porCliente.getOrPut(clientId) { ArrayList() } += candidato
            }
            for ((clientId, doCliente) in porCliente) {
                var completou = false
                var chaveNomeCompletado: String? = null
                var numeroCompletado: NumeroContato? = null
                val nomeCadastro = clientePorId(clientId)?.name?.trim()
                for (candidato in doCliente) {
                    val nome = candidato.contato.nome
                    val clienteDiferente = nomeCadastro?.takeIf { it.isNotEmpty() && chaveGravada(it) != chaveGravada(nome) }
                    val numeroParaCompletar = candidato.contato.numeros.singleOrNull() ?: candidato.numeroDoRotulo
                    when {
                        completou -> {
                            val primeiroNumero = numeroCompletado
                            val numeroAtual = candidato.contato.numeros.singleOrNull()
                            val mesmaDuplicata = chaveNomeCompletado == contactNameKey(nome) &&
                                primeiroNumero != null &&
                                numeroAtual != null &&
                                mesmoTelefone(numeroAtual, primeiroNumero)
                            if (!mesmaDuplicata) pular(nome, MotivoPulo.MESMO_CLIENTE, clienteDiferente)
                        }
                        numeroParaCompletar == null -> pular(nome, MotivoPulo.DOIS_NUMEROS, clienteDiferente)
                        else -> {
                            val telefone = numeroParaCompletar.numero.trim()
                            val cliente = clientePorId(clientId)
                            when {
                                !isValidClientPhone(telefone) || telefone.isEmpty() -> pular(nome, MotivoPulo.TELEFONE_INVALIDO, clienteDiferente)
                                jaGravado(numeroParaCompletar) -> pular(nome, MotivoPulo.JA_E_CLIENTE)
                                cliente == null || cliente.phone.isNotBlank() -> Unit
                                else -> {
                                    check(clientes.updateClientPhone(clientId, telefone) == 1) { "telefone não gravado" }
                                    clienteIndicePorId[clientId]?.let { idx -> todosClientes[idx] = cliente.copy(phone = telefone) }
                                    telefonesGravados.adicionar(numeroParaCompletar)
                                    completados += TelefoneGravado(clientId, telefone)
                                    linhasTelefones += LinhaImportacao.TelefoneCompletado(nome, clientId, telefone, clienteDiferente)
                                    completou = true
                                    chaveNomeCompletado = contactNameKey(nome)
                                    numeroCompletado = numeroParaCompletar
                                }
                            }
                        }
                    }
                }
            }
        }

        // ---- Cliente

        /** As conversas de verdade (não marcadores) com o nome do contato, na ordem do id. Nome que não serve nunca casa. */
        private fun conversasDoNome(nome: String): List<MessagingBindingEntity> {
            if (!isMatchableLabel(nome)) return emptyList()
            return conversasReaisPorNome[chaveGravada(nome)].orEmpty()
        }

        /**
         * Candidatas reais com rótulo de telefone com DDD nos mesmos 8 últimos dígitos de alguma forma com DDD de [numero].
         * Cada conversa existe em um único balde (pois o rótulo só tem uma forma); quando [numero] traz duas formas com o mesmo
         * sufixo de 8 dígitos, o balde é devolvido uma única vez.
         */
        private fun candidatasPorTelefone(numero: NumeroContato): List<Pair<MessagingBindingEntity, NumeroContato>> {
            if (conversasPorTelefonePorSufixo.isEmpty() || !numero.temDdd()) return emptyList()
            val formas = numero.formasParaComparar()
            var primeiroSufixo: String? = null
            var primeiroBalde: List<Pair<MessagingBindingEntity, NumeroContato>>? = null
            var sufixosVistos: HashSet<String>? = null
            var resultado: ArrayList<Pair<MessagingBindingEntity, NumeroContato>>? = null
            for (forma in formas) {
                if (!hasCompletePhoneKey(forma)) continue
                val key = phoneComparisonKey(forma)
                val sufixo = key.takeLast(8)
                val anterior = primeiroSufixo
                if (anterior == null) {
                    primeiroSufixo = sufixo
                    primeiroBalde = conversasPorTelefonePorSufixo[sufixo]
                } else if (sufixo != anterior && (sufixosVistos?.add(sufixo) ?: true)) {
                    val balde = conversasPorTelefonePorSufixo[sufixo] ?: continue
                    if (sufixosVistos == null) sufixosVistos = hashSetOf(anterior, sufixo)
                    val acumulado = resultado ?: ArrayList<Pair<MessagingBindingEntity, NumeroContato>>(
                        (primeiroBalde?.size ?: 0) + balde.size,
                    ).also { acc ->
                        primeiroBalde?.let { acc.addAll(it) }
                        resultado = acc
                    }
                    acumulado.addAll(balde)
                }
            }
            return resultado ?: primeiroBalde ?: emptyList()
        }

        /**
         * Há marcador de "bloquear antes de escrever" com o NOME deste contato, seja qual for a semente do id (H6)? O robô (T8) casa o
         * marcador pelo nome, e [ContatoReconhecido.marcadorId] só conhece `preBlockId(chave do contato)` e `cliente:<id>` do cliente
         * achado pelo telefone: um marcador que ficou sem cliente (cliente bloqueado antes de escrever e depois removido) tem outra
         * semente e passaria. Virar cliente assim faria a 1ª mensagem dele nascer bloqueada, com o robô calado para um cliente.
         */
        private fun marcadorDoNome(nome: String): Boolean {
            if (!isMatchableLabel(nome)) return false
            val chave = contactNameKey(nome)
            if (chave in marcadoresPorNome) return true
            val gravada = chaveGravada(nome)
            return gravada != chave && gravada in marcadoresPorNome
        }

        /** Algum cliente trazido dos contatos já espera este nome (o robô o casaria com os dois)? */
        private fun nomePendenteDeOutro(nome: String): Boolean =
            chaveGravada(nome) in nomesPendentes || chaveLegada(nome) in nomesPendentes

        /**
         * Só liga a conversa se não há dúvida de quem é: nome único na agenda, UMA conversa, e ela sem cliente (nunca se
         * tira a conversa de quem já é cliente).
         */
        private fun conversaParaLigar(
            atual: ContatoReconhecido,
            doNome: List<MessagingBindingEntity> = conversasDoNome(atual.contato.nome),
        ): MessagingBindingEntity? =
            doNome.singleOrNull()?.takeIf { !atual.nomeRepetido && semCliente(it) }

        /**
         * O provisório da mesma pessoa salva com OUTRO nome nos contatos: a dona escolheu "Amigo João", e quem escreveu foi o "João",
         * com o mesmo número. Sem isto nascia um segundo cadastro, e a conversa e os horários ficavam no provisório.
         *
         * Na dúvida não é ninguém: agenda cortada no teto, só um dos dois números com DDD, outro contato com conversa de verdade no
         * mesmo número (mesmo sem provisório), o contato do provisório marcado Bloquear nesta importação, a conversa dele bloqueada,
         * marcador dele, ou o contato dele com mais de um número (o fixo da casa é também o da mãe, e o cadastro com os horários do
         * João viraria o dela). Dois cadastros a dona percebe; o cadastro de um dado a outro, não. O índice evita varrer a lista a
         * cada contato.
         */
        private fun provisorioDoMesmoTelefone(numero: NumeroContato): ProvisorioDeOutro? {
            if (agendaTruncada || !telefonesComProvisorio.contem(numero)) return null
            val noNumero = comConversa.filter { item -> item.contato.numeros.any { mesmoTelefone(it, numero) } }
            val provisorioId = noNumero.map { it.provisorioId }.distinct().singleOrNull() ?: return null
            val todosDoDono = comConversa.filter { it.provisorioId == provisorioId }
            val dono = todosDoDono.firstOrNull() ?: return null
            val nome = dono.contato.nome
            if (todosDoDono.any { (it.chave to it.contato.contactId) in chavesParaBloquear || it.doisNumeros || it.marcadorId != null }) return null
            if (marcadorDoNome(nome) || conversasDoNome(nome).any { it.blocked } || provisorioId in clientesComConversaBloqueada) return null
            val numerosDoDono = ArrayList<NumeroContato>(1)
            for (item in todosDoDono) item.contato.numeros.forEach { juntarNumero(numerosDoDono, it) }
            val numeroDoDono = numerosDoDono.singleOrNull() ?: return null
            if (!mesmoTelefoneSemDuvidaDeDdd(numero, numeroDoDono)) return null
            val cliente = clientePorId(provisorioId)?.takeIf { it.ehProvisorioDoRobo() } ?: return null
            return ProvisorioDeOutro(cliente, nome)
        }

        private suspend fun virarCliente(escolha: EscolhaContato, atual: ContatoReconhecido) {
            val contato = atual.contato
            val nome = contato.nome
            // Regra: quem tem marcador de bloqueio nunca vira cliente sem desfazer o marcador antes. Aqui não se desfaz: pula.
            if (atual.marcadorId != null || marcadorDoNome(nome)) return pular(nome, MotivoPulo.TEM_MARCADOR)
            when (val rec = atual.reconhecimento) {
                is Reconhecimento.JaECliente -> return pular(nome, MotivoPulo.JA_E_CLIENTE, nomeDoClienteSeDiferente(rec.clientId, nome))
                is Reconhecimento.JaEClientePeloWhatsApp -> return pular(nome, MotivoPulo.JA_E_CLIENTE, nomeDoClienteSeDiferente(rec.clientId, nome))
                is Reconhecimento.JaConversou, Reconhecimento.Livre -> Unit
            }
            // O número vale pelo TEXTO: a posição que a tela guardou pode ter mudado de lugar nos contatos.
            val pedido = escolha.numero ?: return pular(nome, MotivoPulo.MUDOU)
            val numero = contato.numeros.firstOrNull { it.numero == pedido.numero } ?: return pular(nome, MotivoPulo.MUDOU)
            val telefone = numero.numero.trim()
            if (telefone.isEmpty() || !isValidClientPhone(telefone)) return pular(nome, MotivoPulo.TELEFONE_INVALIDO)
            if (jaGravado(numero)) return pular(nome, MotivoPulo.JA_E_CLIENTE)

            val doNome = conversasDoNome(nome)
            val conversaDoContato = atual.conversaId?.let { conversaPorId[it] }
            // Conversa bloqueada com este número no rótulo nem sempre entra em `atual.conversaId`, mas é o mesmo WhatsApp, mesmo de pai e filho.
            val bloqueadaPeloTelefone = candidatasPorTelefone(numero).any { (conversa, doRotulo) ->
                conversa.blocked && mesmoTelefoneSemDuvidaDeDdd(numero, doRotulo)
            }
            if (doNome.any { it.blocked } || conversaDoContato?.blocked == true || bloqueadaPeloTelefone) {
                return pular(nome, MotivoPulo.CONVERSA_BLOQUEADA)
            }
            val conversaParaLigar = conversaParaLigar(atual, doNome)
            // Achado só pelo rótulo de telefone, o provisório é de quem usa AQUELE número. Escolhido o outro número do contato, a
            // conversa pode ser da mãe, e o cadastro com os horários dela viraria o dele.
            val provisorioEhDoNumero = doNome.isNotEmpty() || atual.conversaId?.let { id ->
                conversasPorTelefonePorId[id]?.let { doRotulo -> mesmoTelefoneSemDuvidaDeDdd(numero, doRotulo) }
            } == true
            val antesProprio = atual.provisorioId?.takeIf { provisorioEhDoNumero }?.let { clientePorId(it) }?.takeIf { it.ehProvisorioDoRobo() }
            val provisorioDeOutro = if (antesProprio == null && doNome.isEmpty()) provisorioDoMesmoTelefone(numero) else null
            val antes = antesProprio ?: provisorioDeOutro?.cliente
            // Quem é confirmado no provisório já tem a conversa: não há nome a esperar.
            val nomePendente = if (antes == null && doNome.isEmpty() && !atual.nomeRepetido && isMatchableLabel(nome) && !nomePendenteDeOutro(nome)) {
                nomeParaOrigem(contactDisplayName(nome))
            } else {
                null
            }

            val id = antes?.id ?: novoId()
            check(antes != null || clientePorId(id) == null) { "id de cliente repetido" }
            val novo = ClientEntity(
                id = id,
                name = nomeDoCliente(nome, telefone),
                phone = telefone,
                source = encodeOrigem(origemTrazidaDoContato(contato, nomePendente)),
                nameConfirmed = true,
            )
            dao.saveClient(novo)
            val indiceCliente = if (antes != null) (clienteIndicePorId[novo.id] ?: -1) else -1
            if (indiceCliente >= 0) {
                todosClientes[indiceCliente] = novo
            } else {
                clienteIndicePorId[novo.id] = todosClientes.size
                todosClientes += novo
            }
            if (nomePendente != null) nomesPendentes += chaveGravada(nomePendente)
            nomesQueViraramCliente += chaveGravada(nome)
            telefonesGravados.adicionar(numero)
            criados += ClienteGravado(novo, antes, horariosAntes = if (antes == null) emptySet() else clientes.appointmentIds(id).toSet())
            val anteriorId = conversaParaLigar?.let { (conversaPorId[it.conversationId] ?: it).clientId }
            val conversa = when {
                // Confirmado no próprio cadastro: a conversa já é dele. Se ele pediu o barbeiro, o pedido e o aviso continuam.
                antes != null -> ConversaDoNovo.LIGADA
                doNome.isEmpty() -> ConversaDoNovo.NAO_ESCREVEU
                conversaParaLigar != null && acoesGravacao.religarELimpar(conversaParaLigar.conversationId, id, agoraMs) -> {
                    val convId = conversaParaLigar.conversationId
                    val atualizada = dao.messagingBinding(convId)
                    if (atualizada != null) {
                        conversaPorId[convId] = atualizada
                        val donoAtual = atualizada.clientId
                        if (atualizada.blocked && donoAtual != null) clientesComConversaBloqueada += donoAtual
                    }
                    if (anteriorId != null && anteriorId != id && anteriorId in clienteIndicePorId && dao.client(anteriorId) == null) {
                        clienteIndicePorId.remove(anteriorId)
                    }
                    conversasLigadas += convId
                    avisos += convId
                    ConversaDoNovo.LIGADA
                }
                else -> ConversaDoNovo.NAO_LIGADA
            }
            val conversaNoWhatsApp = provisorioDeOutro?.nomeContato?.takeIf { contactNameKey(it) != contactNameKey(nome) }
            linhasClientes += LinhaImportacao.ClienteNovo(nome, id, conversa, conversaNoWhatsApp)
        }

        private fun semCliente(conversa: MessagingBindingEntity): Boolean {
            val dono = (conversaPorId[conversa.conversationId] ?: conversa).clientId ?: return true
            return clientePorId(dono) == null
        }

        private fun nomeDoCliente(nome: String, telefone: String): String =
            safeTake(contactDisplayName(nome), NOME_MAX).trimEnd().takeIf(::isReadableContactName) ?: telefone

        // ---- Bloquear

        private suspend fun bloquear(atual: ContatoReconhecido) {
            val contato = atual.contato
            val nome = contato.nome
            val chaveDoNome = chaveGravada(nome)
            if (chaveDoNome in nomesBloqueados) return
            when (val rec = atual.reconhecimento) {
                is Reconhecimento.JaECliente -> return pular(nome, MotivoPulo.JA_E_CLIENTE, nomeDoClienteSeDiferente(rec.clientId, nome))
                is Reconhecimento.JaEClientePeloWhatsApp -> return pular(nome, MotivoPulo.JA_E_CLIENTE, nomeDoClienteSeDiferente(rec.clientId, nome))
                is Reconhecimento.JaConversou, Reconhecimento.Livre -> Unit
            }
            // Um contato que traz o telefone de um cliente que ESTA importação acabou de criar também já é cliente: o reconhecimento
            // da lista foi feito antes e não o viu (H3). Os clientes novos já foram criados (ver [executar]), então a ordem da lista
            // não muda a resposta (F3). Exceção: quando este contato continua dono de um cadastro provisório não confirmado (porque
            // [provisorioDoMesmoTelefone] recusou dá-lo ao outro contato) ou tem conversa própria aberta não ligada a cliente
            // confirmado (nem ligada nesta importação), o bloqueio pedido nele continua valendo.
            val aindaProvisorio = atual.provisorioId?.let { clientePorId(it)?.ehProvisorioDoRobo() } == true
            if (!aindaProvisorio && !temConversaPropriaAberta(atual) && atual.contato.numeros.any { jaGravado(it) }) {
                return pular(nome, MotivoPulo.JA_E_CLIENTE)
            }
            if (atual.nomeRepetido) return pular(nome, MotivoPulo.NOME_REPETIDO)
            val rotulo = rotuloGravado(nome)
            val rotuloServivel = isMatchableLabel(rotulo)
            val alcancadas = alcancadasParaBloquear(contato)
            val reais = alcancadas.todas
            if (alcancadas.peloTelefone.isEmpty() && !rotuloServivel) return pular(nome, MotivoPulo.NOME_NAO_SERVE)
            if (reais.isEmpty()) {
                // Limitação conhecida: preBlockId usa só contato.chave por compatibilidade com marcadores existentes;
                // em colisão de LOOKUP_KEY, não renovamos nem sobrescrevemos o marcador do irmão.
                val id = preBlockId(contato.chave)
                val existingMarker = conversaPorId[id]
                val marcadorEhDeOutroContatoColidido = marcadorDeOutroContatoColidido(contato.chave, nome, existingMarker)
                val marcadorProprio = atual.marcadorId?.takeUnless { it == id && marcadorEhDeOutroContatoColidido }
                if (marcadorProprio == null && !marcadorDoNome(nome) && marcadorEhDeOutroContatoColidido) {
                    return pular(nome, MotivoPulo.MUDOU)
                }
                if (marcadorProprio != null || existingMarker != null || marcadorDoNome(nome)) {
                    val idsParaRenovar = if (marcadorEhDeOutroContatoColidido) {
                        listOfNotNull(marcadorProprio)
                    } else {
                        listOfNotNull(marcadorProprio, id)
                    }
                    renovarMarcadores(nome, idsParaRenovar)
                    return pular(nome, MotivoPulo.TEM_MARCADOR)
                }
                gravarMarcador(id, rotulo, contato, variosNumeros = numerosDistintos(contato).size > 1)
                bloqueiosFeitos += linhasBloqueios.size to contato
                linhasBloqueios += LinhaImportacao.Bloqueado(nome, jaEstava = false)
                nomesBloqueados += chaveDoNome
            } else {
                val idsParaBloquear = reais.map { it.conversationId }.filter { it !in fotosPorConversa }
                // Foto e bloqueio numa transação só (esta): uma mensagem entre os dois não some no desfazer.
                val novasFotos = if (idsParaBloquear.isEmpty()) emptyList() else acoesGravacao.bloquearComFotos(idsParaBloquear)
                for (foto in novasFotos) {
                    val bloqueada = foto.binding.copy(blocked = true, paused = true, invalidStreak = 0, pausedAt = 0L)
                    conversaPorId[bloqueada.conversationId] = bloqueada
                    bloqueada.clientId?.let { clientesComConversaBloqueada += it }
                    fotosPorConversa[bloqueada.conversationId] = foto
                    avisos += bloqueada.conversationId
                }
                val fotosDoContato = reais.mapNotNull { fotosPorConversa[it.conversationId] }
                for (foto in fotosDoContato) {
                    bloqueios += BloqueioGravado(nome, foto)
                }
                val jaBloqueadas = reais.filter { it.conversationId in jaBloqueadasNoInicio }.mapTo(HashSet()) { it.conversationId }
                // Se o contato tem mais números distintos do que conversas alcançadas, quem escrever por um número ainda
                // sem conversa chega como conversa nova com o nome: o marcador é que a bloqueia.
                // Limitação conhecida: preBlockId usa só contato.chave por compatibilidade com marcadores existentes.
                val id = preBlockId(contato.chave)
                val existingMarker = conversaPorId[id]
                val marcadorEhDeOutroContatoColidido = marcadorDeOutroContatoColidido(contato.chave, nome, existingMarker)
                val marcadorProprio = atual.marcadorId?.takeUnless { it == id && marcadorEhDeOutroContatoColidido }
                val faltando = numerosSemConversaAlcancada(contato, reais)
                val faltaOutroNumero = rotuloServivel && faltando > 0 &&
                    marcadorProprio == null && existingMarker == null && !marcadorDoNome(nome)
                if (faltaOutroNumero) {
                    gravarMarcador(id, rotulo, contato, variosNumeros = faltando > 1)
                } else if (rotuloServivel) {
                    val idsParaRenovar = if (marcadorEhDeOutroContatoColidido) {
                        listOfNotNull(marcadorProprio)
                    } else {
                        listOfNotNull(marcadorProprio, id)
                    }
                    renovarMarcadores(nome, idsParaRenovar)
                }
                // O marcador deste contato e as conversas dele são a mesma pessoa: desbloquear à mão solta os dois.
                val marcadorParaJunto = if (faltaOutroNumero) conversaPorId[id] else existingMarker
                if (!marcadorEhDeOutroContatoColidido && marcadorParaJunto?.let { isContactPreBlock(it) } == true) {
                    for (conversa in conversasParaJunto(contato, id, alcancadas)) {
                        if (dao.insertEvent(InboundEventEntity(juntoEventKey(id, conversa.conversationId), agoraMs)) != -1L) {
                            juntosCriados += JuntoGravado(id, conversa.conversationId, agoraMs)
                        }
                    }
                }
                val mudou = fotosDoContato.isNotEmpty() || faltaOutroNumero
                if (mudou) {
                    if (jaBloqueadas.isNotEmpty()) jaBloqueadasPorNome[nome] = jaBloqueadas
                    bloqueiosFeitos += linhasBloqueios.size to contato
                }
                linhasBloqueios += LinhaImportacao.Bloqueado(nome, jaEstava = !mudou)
                nomesBloqueados += chaveDoNome
            }
        }

        private fun marcadorDeOutroContatoColidido(
            chave: String,
            nome: String,
            existingMarker: MessagingBindingEntity?,
        ): Boolean =
            porChave[chave].orEmpty().size > 1 &&
                existingMarker != null &&
                isContactPreBlock(existingMarker) &&
                contactNameKey(existingMarker.displayLabel) !in chavesDoMarcador(nome)

        private suspend fun gravarMarcador(id: String, rotulo: String, contato: ContatoCelular, variosNumeros: Boolean) {
            val marcador = MessagingBindingEntity(
                conversationId = id, displayLabel = rotulo, clientId = null, paused = true, lastSeenAt = 0L,
                blocked = true, pausedAt = 0L,
            )
            dao.saveMessagingBinding(marcador)
            val anterior = conversaPorId.put(id, marcador)
            val chaveRotulo = chaveGravada(rotulo)
            val chaveCompletaRotulo = contactNameKey(rotulo)
            if (anterior != null && isContactPreBlock(anterior)) {
                val chaveAntiga = chaveGravada(anterior.displayLabel)
                val chaveCompletaAntiga = contactNameKey(anterior.displayLabel)
                if (chaveAntiga != chaveRotulo) removerDoIndice(marcadoresPorNome, chaveAntiga, id)
                if (chaveCompletaAntiga != chaveCompletaRotulo) {
                    removerDoIndice(marcadoresPorContactNameKey, chaveCompletaAntiga, id)
                }
            }
            adicionarOuSubstituir(marcadoresPorNome, chaveRotulo, marcador)
            adicionarOuSubstituir(marcadoresPorContactNameKey, chaveCompletaRotulo, marcador)
            if (variosNumeros) {
                dao.insertEvent(InboundEventEntity(variosEventKey(id), agoraMs))
            } else {
                dao.deleteInboundEvent(variosEventKey(id))
            }
            gravarEscolhaDoDono(dao, marcadoEventKey(id), agoraMs)
            marcadores += MarcadorGravado(id, contato.nome, umNumeroSo = numerosDistintos(contato).size <= 1)
        }

        private fun adicionarOuSubstituir(
            mapa: HashMap<String, MutableList<MessagingBindingEntity>>,
            chave: String,
            marcador: MessagingBindingEntity,
        ) {
            val lista = mapa.getOrPut(chave) { ArrayList(1) }
            val idx = lista.indexOfFirst { it.conversationId == marcador.conversationId }
            if (idx >= 0) lista[idx] = marcador else lista += marcador
        }

        private fun removerDoIndice(
            mapa: HashMap<String, MutableList<MessagingBindingEntity>>,
            chave: String,
            conversationId: String,
        ) {
            val lista = mapa[chave] ?: return
            lista.removeAll { it.conversationId == conversationId }
            if (lista.isEmpty()) mapa.remove(chave)
        }

        /** O dono pediu o bloqueio de novo e o marcador já existia: vale a hora de agora, mais nova que qualquer desbloqueio à mão. */
        private suspend fun renovarMarcadores(nome: String, ids: List<String>) {
            val chave = chaveGravada(nome)
            val chaveRotulo = contactNameKey(rotuloGravado(nome))
            val candidatos = ArrayList<String>(ids.size + 2)
            candidatos += ids
            marcadoresPorNome[chave]?.forEach { candidatos += it.conversationId }
            if (chaveRotulo != chave) {
                marcadoresPorNome[chaveRotulo]?.forEach { candidatos += it.conversationId }
            }
            for (id in candidatos.distinct()) {
                val marcador = conversaPorId[id] ?: continue
                if (!isContactPreBlock(marcador)) continue
                val chaveEvento = marcadoEventKey(id)
                // Se renovado mais de uma vez na mesma importação, preserva a hora original de antes dela.
                val antesEm = if (id in marcadoresRenovados) marcadoresRenovados.getValue(id).antesEm else dao.inboundEventAt(chaveEvento)
                gravarEscolhaDoDono(dao, chaveEvento, agoraMs)
                val gravadoEm = dao.inboundEventAt(chaveEvento) ?: continue
                marcadoresRenovados[id] = MarcadorRenovado(id, antesEm, gravadoEm)
            }
        }

        private fun numerosDistintos(contato: ContatoCelular): List<NumeroContato> {
            val distintos = ArrayList<NumeroContato>(contato.numeros.size)
            for (numero in contato.numeros) juntarNumero(distintos, numero)
            return distintos
        }

        /**
         * Quantos números distintos do contato ficaram sem conversa alcançada em [alcancadas]. Conversas com rótulo de
         * telefone cobrem os números a que correspondem; conversas pelo nome cobrem até a própria quantidade (não se sabe
         * de qual número vieram), menos as de cliente com outro telefone ([cadastroDeOutroTelefone]): essas continuam bloqueadas, mas
         * podem ser de outra pessoa com o mesmo nome, e a escolhida ficaria sem bloqueio nenhum.
         * Acima de 1, o marcador ganha a marca `varios:` para continuar valendo para os outros números.
         */
        private fun numerosSemConversaAlcancada(
            contato: ContatoCelular,
            alcancadas: List<MessagingBindingEntity>,
        ): Int {
            val distintos = numerosDistintos(contato)
            val idsComTelefone = HashSet<String>()
            val numerosAlcancados = ArrayList<NumeroContato>()
            for (conversa in alcancadas) {
                val numeroDoRotulo = conversasPorTelefonePorId[conversa.conversationId] ?: continue
                if (idsComTelefone.add(conversa.conversationId)) {
                    numerosAlcancados += numeroDoRotulo
                }
            }
            val semTelefoneAlcancado = distintos.count { numero ->
                numerosAlcancados.none { alcancado -> mesmoTelefoneSemDuvidaDeDdd(numero, alcancado) }
            }
            val peloNome = alcancadas.count { it.conversationId !in idsComTelefone && !cadastroDeOutroTelefone(it, contato) }
            return (semTelefoneAlcancado - peloNome).coerceAtLeast(0)
        }

        /** O cliente da [conversa] tem telefone, e nenhum número do [contato] é ele. Não prova outra pessoa: o do cadastro pode estar velho. */
        private fun cadastroDeOutroTelefone(conversa: MessagingBindingEntity, contato: ContatoCelular): Boolean {
            val donoId = (conversaPorId[conversa.conversationId] ?: conversa).clientId
            val telefone = donoId?.let { clientePorId(it) }?.phone.orEmpty()
            return telefone.isNotBlank() && contato.numeros.none { mesmoTelefone(it, NumeroContato(telefone, null, 0, null)) }
        }

        private fun indexarContatoMarcado(indice: Int, contato: ContatoCelular) {
            for (numero in contato.numeros) {
                val formas = numero.formasParaComparar()
                if (formas.isEmpty()) continue
                val temDdd = formas.any(::hasCompletePhoneKey)
                for (forma in formas) {
                    val key = phoneComparisonKey(forma)
                    if (key.isEmpty()) continue
                    val destino = when {
                        temDdd && hasCompletePhoneKey(forma) -> marcadosComDddPorSufixo
                        !temDdd -> marcadosSemDddPorSufixo
                        else -> continue
                    }
                    val lista = destino.getOrPut(key.takeLast(8)) { ArrayList(1) }
                    if (lista.lastOrNull() != indice) lista += indice
                }
            }
        }

        /**
         * O [numero] pode ser usado para achar conversas com rótulo de telefone ao bloquear? Só com DDD, e só quando nenhum
         * outro contato marcado nesta importação tem esse mesmo número — salvo se todos os marcados com esse número são
         * Bloquear ou são a mesma pessoa (mesmo nome e [saoMesmaPessoa]).
         */
        private fun telefoneSemConflitoNosMarcados(numero: NumeroContato): Boolean {
            if (!numero.temDdd()) return false
            val formas = numero.formasParaComparar()
            return cacheSemConflitoNosMarcados.getOrPut(formas) {
                avaliarTelefoneSemConflitoNosMarcados(numero, formas)
            }
        }

        private fun avaliarTelefoneSemConflitoNosMarcados(numero: NumeroContato, formas: List<String>): Boolean {
            val indices = HashSet<Int>()
            val comONumero = ArrayList<ContatoCelular>(2)
            fun coletar(balde: ArrayList<Int>?) {
                if (balde == null) return
                for (indice in balde) {
                    if (!indices.add(indice)) continue
                    val marcado = contatosMarcados[indice]
                    if (marcado.numeros.any { mesmoTelefone(it, numero) }) comONumero += marcado
                }
            }
            for (forma in formas) {
                val key = phoneComparisonKey(forma)
                if (key.isEmpty()) continue
                val sufixo = key.takeLast(8)
                if (hasCompletePhoneKey(forma)) coletar(marcadosComDddPorSufixo[sufixo])
                coletar(marcadosSemDddPorSufixo[sufixo])
            }
            if (comONumero.size <= 1) return true
            if (comONumero.all { (it.chave to it.contactId) in chavesParaBloquear }) return true
            return comONumero.map { chaveGravada(it.nome) }.distinct().size == 1 && saoMesmaPessoa(comONumero)
        }

        /**
         * As conversas reais (não marcadores) que o bloqueio deste contato alcança: as com o nome dele e as cujo rótulo tem
         * cara de telefone igual a um número dele com DDD dos dois lados ([mesmoTelefoneSemDuvidaDeDdd]), sem conflito entre
         * contatos marcados que não sejam a mesma pessoa.
         */
        private fun alcancadasParaBloquear(contato: ContatoCelular): ConversasAlcancadas {
            val peloNome = conversasDoNome(contato.nome)
            // Antes de olhar os marcados: sem conversa com rótulo de telefone não há o que comparar (a conta seria ao quadrado).
            if (conversasPorTelefonePorSufixo.isEmpty()) return ConversasAlcancadas(peloNome, emptyList())
            val casadasPorId = LinkedHashMap<String, Pair<MessagingBindingEntity, MutableList<NumeroContato>>>()
            for (numero in contato.numeros) {
                for ((conversa, numeroDoRotulo) in candidatasPorTelefone(numero)) {
                    if (!mesmoTelefoneSemDuvidaDeDdd(numero, numeroDoRotulo)) continue
                    val entrada = casadasPorId.getOrPut(conversa.conversationId) { conversa to ArrayList(1) }
                    entrada.second += numero
                }
            }
            if (casadasPorId.isEmpty()) return ConversasAlcancadas(peloNome, emptyList())
            val semConflito = HashMap<NumeroContato, Boolean>()
            val peloTelefone = casadasPorId.values
                .mapNotNull { (conversa, numeros) ->
                    conversa.takeIf { numeros.any { n -> semConflito.getOrPut(n) { telefoneSemConflitoNosMarcados(n) } } }
                }
                .sortedBy { it.conversationId }
            return ConversasAlcancadas(peloNome, peloTelefone)
        }

        private fun conversasParaBloquear(contato: ContatoCelular): List<MessagingBindingEntity> =
            alcancadasParaBloquear(contato).todas

        /**
         * Quais conversas ganham `junto:` com [marcadorId]: as casadas pelo telefone; só pelo nome, a única com esse nome na
         * barbearia, sem outro marcador igual e sem cliente cujo telefone não seja deste contato. Homônimo sem cadastro e fora da
         * agenda ainda passaria: o WhatsApp mostra o número de quem não está salvo, e o contrário prenderia o 2º número da mesma pessoa.
         */
        private fun conversasParaJunto(
            contato: ContatoCelular,
            marcadorId: String,
            alcancadas: ConversasAlcancadas,
        ): List<MessagingBindingEntity> {
            if (alcancadas.peloTelefone.isNotEmpty()) return alcancadas.peloTelefone
            val unica = alcancadas.peloNome.singleOrNull() ?: return emptyList()
            val chaves = chavesDoMarcador(contato.nome)
            if (chaves.any { c -> marcadoresPorContactNameKey[c].orEmpty().any { it.conversationId != marcadorId } }) {
                return emptyList()
            }
            return if (cadastroDeOutroTelefone(unica, contato)) emptyList() else listOf(unica)
        }

        /**
         * Este contato tem conversa real aberta (não marcador) que não foi ligada a um cliente nesta importação nem pertence a
         * um cliente confirmado? Com nome repetido não há conversa própria, e se a mesma pessoa (mesmo nome) virou cliente nesta
         * importação a conversa é dela: Cliente vence Bloquear.
         */
        private fun temConversaPropriaAberta(atual: ContatoReconhecido): Boolean {
            if (atual.nomeRepetido || chaveGravada(atual.contato.nome) in nomesQueViraramCliente) return false
            val abertas = conversasParaBloquear(atual.contato).mapNotNull { conversa ->
                // Conversa já bloqueada por outro contato marcado Bloquear nesta mesma importação ainda era própria aberta.
                fotosPorConversa[conversa.conversationId]?.binding
                    ?: conversaPorId[conversa.conversationId]?.takeIf { !isContactPreBlock(it) && !it.blocked }
            }
            if (abertas.isEmpty()) return false
            return abertas.all { conversa ->
                if (conversa.conversationId in conversasLigadas) return@all false
                val dono = conversa.clientId?.let { clientePorId(it) }
                dono == null || dono.ehProvisorioDoRobo()
            }
        }

        /**
         * Depois de toda a importação, avisa cada bloqueio feito (marcador ou conversa própria) se outro contato da agenda tem
         * número em comum e conversa de verdade ainda aberta: o bloqueio pelo nome não alcança essa conversa.
         */
        private suspend fun anotarOutrosQueEscreveram() {
            if (bloqueiosFeitos.isEmpty()) return
            // Relê as conversas do banco dentro da mesma transação para enxergar bloqueios feitos nesta importação.
            conversas = clientes.allMessagingBindings()
            val chavesAbertas = conversas
                .filter { !isContactPreBlock(it) && !it.blocked && isMatchableLabel(it.displayLabel) }
                .mapTo(HashSet()) { chaveGravada(it.displayLabel) }
            if (chavesAbertas.isEmpty()) return
            val comConversaAberta = comConversa
                .filter { !it.nomeRepetido && isMatchableLabel(it.contato.nome) && chaveGravada(it.contato.nome) in chavesAbertas }
                .map { it.contato }
            if (comConversaAberta.isEmpty()) return

            // Indexa os contatos com conversa aberta pelos 8 últimos dígitos da chave de comparação (mesma partição de
            // TelefonesVistos), evitando varrer todos os contatos com conversa aberta para cada bloqueio feito (O(N×M)).
            val comDddPorSufixo = HashMap<String, ArrayList<Int>>()
            val semDddDeQuemTemDddPorSufixo = HashMap<String, ArrayList<Int>>()
            val deQuemNaoTemDddPorSufixo = HashMap<String, ArrayList<Int>>()
            for (pos in comConversaAberta.indices) {
                val outro = comConversaAberta[pos]
                for (numero in outro.numeros) {
                    val formas = numero.formasParaComparar()
                    if (formas.isEmpty()) continue
                    val temDdd = formas.any(::hasCompletePhoneKey)
                    for (forma in formas) {
                        val key = phoneComparisonKey(forma)
                        if (key.isEmpty()) continue
                        val destino = when {
                            !temDdd -> deQuemNaoTemDddPorSufixo
                            hasCompletePhoneKey(forma) -> comDddPorSufixo
                            else -> semDddDeQuemTemDddPorSufixo
                        }
                        val balde = destino.getOrPut(key.takeLast(8)) { ArrayList(1) }
                        if (balde.lastOrNull() != pos) balde += pos
                    }
                }
            }

            for ((indice, bloqueado) in bloqueiosFeitos) {
                val keyDoBloqueado = chaveGravada(bloqueado.nome)
                var aceitosSet: HashSet<Int>? = null
                var aceitosLista: ArrayList<Int>? = null
                for (numero in bloqueado.numeros) {
                    val formas = numero.formasParaComparar()
                    if (formas.isEmpty()) continue
                    val temDdd = formas.any(::hasCompletePhoneKey)
                    var testadosNesteNumero: HashSet<Int>? = null
                    fun conferir(balde: ArrayList<Int>?) {
                        if (balde == null) return
                        for (pos in balde) {
                            if (aceitosSet?.contains(pos) == true) continue
                            val testados = testadosNesteNumero ?: HashSet<Int>(4).also { testadosNesteNumero = it }
                            if (!testados.add(pos)) continue
                            val outro = comConversaAberta[pos]
                            if (outro.chave == bloqueado.chave && outro.contactId == bloqueado.contactId) continue
                            if (chaveGravada(outro.nome) == keyDoBloqueado) continue
                            if (outro.numeros.any { mesmoTelefone(numero, it) }) {
                                (aceitosSet ?: HashSet<Int>(4).also { aceitosSet = it }) += pos
                                (aceitosLista ?: ArrayList<Int>(4).also { aceitosLista = it }) += pos
                            }
                        }
                    }
                    for (forma in formas) {
                        val key = phoneComparisonKey(forma)
                        if (key.isEmpty()) continue
                        val sufixo = key.takeLast(8)
                        if (temDdd) {
                            if (hasCompletePhoneKey(forma)) conferir(comDddPorSufixo[sufixo])
                            conferir(deQuemNaoTemDddPorSufixo[sufixo])
                        } else {
                            conferir(comDddPorSufixo[sufixo])
                            conferir(semDddDeQuemTemDddPorSufixo[sufixo])
                            conferir(deQuemNaoTemDddPorSufixo[sufixo])
                        }
                    }
                }
                val encontrados = aceitosLista ?: continue
                if (encontrados.size > 1) encontrados.sort()
                val nomesVistos = HashSet<String>(encontrados.size * 2)
                val outros = ArrayList<String>(encontrados.size)
                for (pos in encontrados) {
                    val contato = comConversaAberta[pos]
                    if (nomesVistos.add(chaveGravada(contato.nome))) {
                        outros += contato.nome
                    }
                }
                if (outros.isNotEmpty()) {
                    linhasBloqueios[indice] = linhasBloqueios[indice].copy(outrosQueEscreveram = outros)
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------
    // Desfazer
    // ------------------------------------------------------------------------------------------------------------------

    /** O que o Desfazer faria agora, sem mudar nada (a pergunta 10b). Lê numa transação só, para os números fecharem entre si. */
    suspend fun preverDesfazer(recibo: ReciboImportacao): EfeitoDesfazer = withContext(io) {
        db.withTransaction { Desfazimento(recibo, agora(), executar = false).rodar() }
    }

    /**
     * Desfaz a importação, numa transação só, olhando o banco DE AGORA:
     * - cliente criado que nunca teve horário nem conversa: SAI, mas só se continua exatamente como foi gravado (nome, telefone,
     *   confirmação e origem). Se a dona mexeu em qualquer um deles, fica como está (é dela);
     * - cliente criado (ou completado) COM horário ou conversa: fica, e só perde o telefone que veio dos contatos, se ainda for o
     *   mesmo (nome e o resto não se tocam). Se o telefone já é outro (a dona o corrigiu), fica exatamente como está;
     * - cadastro provisório do robô confirmado pela importação: nunca é apagado (já existia). Se ninguém mexeu nele, volta inteiro ao
     *   que era (nome, telefone, origem e nome confirmado), e o horário marcado depois fica. Se a dona mudou qualquer um dos quatro,
     *   ele é dela: vale a regra de cima. Devolver só os outros faria o robô perguntar o nome de novo e apagar a correção dela;
     * - marcador: desbloqueado (apagado) só se o NOME do marcador é o do contato; se o robô já o transformou em conversa de
     *   verdade (T8), desbloqueia a conversa bloqueada com esse nome, mas só se for UMA (com duas, não dá para saber qual é a da
     *   importação: nenhuma é desbloqueada e o nome vai para "seguem bloqueados"). Conversas reais que já estavam bloqueadas no
     *   início da importação ficam de fora e nunca são soltas;
     * - conversas que a importação bloqueou: voltam como estavam (foto), TODAS as da mesma pessoa juntas ou nenhuma; se alguma
     *   mudou desde então (desbloqueada e bloqueada de novo, outro cliente, cliente apagado), a pessoa continua bloqueada.
     * [preverDesfazer] aplica as mesmas regras sem gravar, então o aviso de antes de desfazer é o que o desfazer faz.
     * Repetir é seguro. Falha no meio: nada muda e [ResultadoDesfazer.Falhou]. É também [ResultadoDesfazer.Falhou] (sem escrever) quando
     * uma manutenção do banco (restaurar cópia, apagar dados) está rodando ou terminou depois da importação: o recibo é de outro banco.
     */
    suspend fun desfazer(recibo: ReciboImportacao): ResultadoDesfazer {
        recibo.desfeito?.let { return it }
        if (!trava.tryLock()) return ResultadoDesfazer.EmAndamento
        try {
            // NonCancellable: girar cancela quem chamou, e um cancelamento logo depois do commit deixava o banco desfeito e o recibo sem
            // saber. Confirmado o Desfazer, ele vai até o fim e o recibo sempre conta o que aconteceu.
            return withContext(io + NonCancellable) {
                recibo.desfeito?.let { return@withContext it }
                try {
                    // Mesma regra da gravação: nada se desfaz durante uma manutenção, nem com o recibo de um banco que ela trocou.
                    val efeito = DataMaintenanceLock.withProcessingIfIdle {
                        db.withTransaction {
                            check(ManutencoesTerminadas.contar() == recibo.manutencoesAoGravar) { "os dados foram trocados depois da importação" }
                            Desfazimento(recibo, agora(), executar = true).rodar()
                        }
                    }
                    if (efeito == null) {
                        ResultadoDesfazer.Falhou.also { recibo.desfazerFalhou = true }
                    } else {
                        ResultadoDesfazer.Desfeito(efeito).also {
                            recibo.desfeito = it
                            recibo.desfazerFalhou = false
                        }
                    }
                } catch (cancelado: CancellationException) {
                    throw cancelado
                } catch (_: RuntimeException) {
                    ResultadoDesfazer.Falhou.also { recibo.desfazerFalhou = true }
                }
            }
        } finally {
            trava.unlock()
        }
    }

    private inner class Desfazimento(
        private val recibo: ReciboImportacao,
        private val agoraMs: Long,
        private val executar: Boolean,
    ) {
        private val saem = ArrayList<String>()
        private val desbloqueados = ArrayList<String>()
        private val continuam = ArrayList<String>()
        private val ficam = ArrayList<String>()
        private val seguem = ArrayList<String>()
        private val parciais = ArrayList<String>()
        private val voltam = ArrayList<String>()
        private val voltamComHorario = ArrayList<String>()
        private val clientesIdsCarregados = HashSet<String>()
        private val clientesPorId = HashMap<String, ClientEntity>()
        private var sessoesCarregadas = false
        private val clientesComSessao = HashSet<String>()

        suspend fun rodar(): EfeitoDesfazer {
            val idsComFoto = recibo.bloqueios.mapTo(HashSet()) { it.foto.binding.conversationId }
            val snapshot = SnapshotBloqueios(idsComFoto)
            garantirClientesEmLote(idsComFoto)
            precarregarBindingsEmLote(snapshot)
            for (gravado in recibo.clientes) desfazerCliente(gravado, snapshot)
            for (gravado in recibo.telefones) desfazerTelefone(gravado)
            desfazerBloqueios(snapshot)
            if (executar) {
                desfazerMarcadoresRenovados(snapshot)
                desfazerJuntosCriados()
            }
            return EfeitoDesfazer(saem, desbloqueados, continuam, ficam, seguem, voltam, voltamComHorario, parciais)
        }

        private suspend fun precarregarBindingsEmLote(snapshot: SnapshotBloqueios) {
            val conversaIds = LinkedHashSet<String>()
            val clientIdsComBinding = LinkedHashSet<String>()
            val clientIdsBloqueios = LinkedHashSet<String>()
            for (b in recibo.bloqueios) {
                conversaIds += b.foto.binding.conversationId
                b.foto.binding.clientId?.let { clientIdsBloqueios += it }
            }
            for (m in recibo.marcadores) conversaIds += m.id
            for (r in recibo.marcadoresRenovados) conversaIds += r.id
            for (c in recibo.clientes) clientIdsComBinding += c.cliente.id
            snapshot.precarregar(conversaIds, clientIdsComBinding, clientIdsBloqueios)
        }

        private suspend fun garantirClientesEmLote(idsComFoto: Set<String>) {
            if (recibo.clientes.isEmpty() && recibo.telefones.isEmpty() && idsComFoto.size <= 1) return
            val ids = LinkedHashSet<String>()
            for (c in recibo.clientes) ids += c.cliente.id
            for (t in recibo.telefones) ids += t.clientId
            if (idsComFoto.size > 1 || recibo.clientes.isNotEmpty()) {
                for (b in recibo.bloqueios) b.foto.binding.clientId?.let { ids += it }
            }
            ids.removeAll(clientesIdsCarregados)
            if (ids.isEmpty()) return
            clientesIdsCarregados += ids
            for (lote in ids.chunked(500)) {
                for (c in dao.clientsByIds(lote)) clientesPorId[c.id] = c
            }
        }

        private suspend fun obterCliente(clientId: String): ClientEntity? {
            if (clientId in clientesIdsCarregados) return clientesPorId[clientId]
            clientesIdsCarregados += clientId
            return dao.client(clientId)?.also { clientesPorId[clientId] = it }
        }

        private suspend fun clienteTemSessao(clientId: String): Boolean {
            if (!sessoesCarregadas) {
                sessoesCarregadas = true
                clientesComSessao += clientes.sessionClientIds()
            }
            return clientId in clientesComSessao
        }

        private suspend fun desfazerJuntosCriados() {
            for (gravado in recibo.juntosCriados) {
                val evento = juntoEventKey(gravado.marcadorId, gravado.conversaId)
                if (dao.inboundEventAt(evento) == gravado.gravadoEm) dao.deleteInboundEvent(evento)
            }
        }

        private suspend fun desfazerMarcadoresRenovados(snapshot: SnapshotBloqueios) {
            for (renovado in recibo.marcadoresRenovados) {
                val atual = snapshot.obterPorId(renovado.id) ?: continue
                if (!isContactPreBlock(atual)) continue
                val chave = marcadoEventKey(renovado.id)
                if (dao.inboundEventAt(chave) != renovado.gravadoEm) continue
                if (renovado.antesEm != null) {
                    gravarMarcaComHora(dao, chave, renovado.antesEm)
                } else {
                    dao.deleteInboundEvent(chave)
                }
            }
        }

        private suspend fun perderTelefone(atual: ClientEntity) {
            if (executar) {
                check(clientes.updateClientPhone(atual.id, "") == 1) { "telefone não apagado" }
                clientesPorId[atual.id] = atual.copy(phone = "")
            }
        }

        private suspend fun desfazerCliente(gravado: ClienteGravado, snapshot: SnapshotBloqueios) {
            val criado = gravado.cliente
            val atual = obterCliente(criado.id) ?: return
            val horarios = clientes.appointmentRowCount(atual.id)
            val temHorario = horarios > 0
            val temConversa = snapshot.clienteTemBinding(atual.id) || clienteTemSessao(atual.id)
            val comoFoiGravado = atual.name == criado.name && atual.phone == criado.phone &&
                atual.nameConfirmed == criado.nameConfirmed && atual.source == criado.source
            val antes = gravado.antes
            when {
                antes != null && comoFoiGravado -> {
                    if (executar) {
                        dao.saveClient(antes)
                        clientesPorId[antes.id] = antes
                    }
                    val temHorarioNovo = clientes.confirmedAppointmentIds(atual.id).any { it !in gravado.horariosAntes }
                    if (temHorarioNovo) voltamComHorario += atual.name else voltam += atual.name
                }
                temHorario || temConversa -> when {
                    // O telefone que o provisório já tinha não veio dos contatos: volta ele, nunca o vazio.
                    antes != null && antes.phone.isNotBlank() && atual.phone == criado.phone -> {
                        if (executar) {
                            check(clientes.updateClientPhone(atual.id, antes.phone) == 1) { "telefone não devolvido" }
                            clientesPorId[atual.id] = atual.copy(phone = antes.phone)
                        }
                        ficam += atual.name
                    }
                    atual.phone == criado.phone -> {
                        perderTelefone(atual)
                        continuam += atual.name
                    }
                    atual.phone.isBlank() -> Unit
                    else -> ficam += atual.name
                }
                !comoFoiGravado -> ficam += atual.name
                !executar -> if (acoes.temLembreteDoCliente(atual.id)) ficam += atual.name else saem += atual.name
                // A mesma regra de quem pode sair: sem horário nem lembrete. Aqui a transação é a nossa, então o horário não aparece no meio.
                acoes.removerCliente(atual.id, agoraMs) == ResultadoRemocao.Removido -> {
                    clientesPorId.remove(atual.id)
                    saem += atual.name
                }
                else -> ficam += atual.name
            }
        }

        private suspend fun desfazerTelefone(gravado: TelefoneGravado) {
            val atual = obterCliente(gravado.clientId) ?: return
            when {
                atual.phone == gravado.telefone -> {
                    perderTelefone(atual)
                    continuam += atual.name
                }
                atual.phone.isBlank() -> Unit
                else -> ficam += atual.name
            }
        }

        private inner class SnapshotBloqueios(private val idsComFoto: Set<String>) {
            private var carregado = false
            private val porId = HashMap<String, MessagingBindingEntity>()
            private val conversasIdsPrecarregados = HashSet<String>()
            private val conversasPorIdPrecarregadas = HashMap<String, MessagingBindingEntity>()
            private val clientesIdsComBindingPrecarregados = HashSet<String>()
            private val clientesComBinding = HashSet<String>()
            private val clientesComBindingsAtivosPrecarregados = HashSet<String>()
            private val bindingsAtivosPorClientePrecarregados = HashMap<String, MutableList<MessagingBindingEntity>>()
            private val bindingsAtivosPorCliente = HashMap<String, MutableList<MessagingBindingEntity>>()
            private val idsAindaBloqueadas = HashSet<String>()
            private val chavesAindaBloqueadas = HashSet<String>()
            private val nascidasBloqueadasPorChave = HashMap<String, MutableList<MessagingBindingEntity>>()

            suspend fun precarregar(
                conversaIds: Set<String>,
                clientIdsComBinding: Set<String>,
                clientIdsBloqueios: Set<String>,
            ) {
                if (conversaIds.isNotEmpty()) {
                    conversasIdsPrecarregados += conversaIds
                    for (lote in conversaIds.chunked(500)) {
                        if (lote.isEmpty()) continue
                        for (b in clientes.messagingBindingsByIds(lote)) {
                            conversasPorIdPrecarregadas[b.conversationId] = b
                        }
                    }
                }
                if (clientIdsComBinding.isNotEmpty()) {
                    clientesIdsComBindingPrecarregados += clientIdsComBinding
                    for (lote in clientIdsComBinding.chunked(500)) {
                        if (lote.isEmpty()) continue
                        clientesComBinding += clientes.bindingClientIdsForClients(lote)
                    }
                }
                if (clientIdsBloqueios.isNotEmpty()) {
                    clientesComBindingsAtivosPrecarregados += clientIdsBloqueios
                    for (lote in clientIdsBloqueios.chunked(500)) {
                        if (lote.isEmpty()) continue
                        for (b in clientes.bindingsForClients(lote)) {
                            val donoId = b.clientId ?: continue
                            bindingsAtivosPorClientePrecarregados.getOrPut(donoId) { ArrayList(1) } += b
                        }
                    }
                }
            }

            suspend fun garantir() {
                if (carregado) return
                carregado = true
                // Carrega uma única vez se alguma etapa precisar varrer a tabela de vínculos.
                for (b in clientes.allMessagingBindings()) {
                    porId[b.conversationId] = b
                    val donoId = b.clientId
                    if (donoId != null) {
                        clientesComBinding += donoId
                        if (!b.blocked) {
                            bindingsAtivosPorCliente.getOrPut(donoId) { ArrayList(1) } += b
                        }
                    }
                    if (isContactPreBlock(b) || !b.blocked) continue
                    if (b.conversationId in recibo.jaBloqueadasAoGravar) {
                        idsAindaBloqueadas += b.conversationId
                        if (isMatchableLabel(b.displayLabel)) {
                            chavesAindaBloqueadas += contactNameKey(b.displayLabel)
                        }
                    } else if (b.conversationId !in idsComFoto && isMatchableLabel(b.displayLabel)) {
                        nascidasBloqueadasPorChave.getOrPut(contactNameKey(b.displayLabel)) { ArrayList(1) } += b
                    }
                }
            }

            suspend fun obterPorId(id: String): MessagingBindingEntity? {
                if (carregado) return porId[id]
                if (id in conversasIdsPrecarregados) return conversasPorIdPrecarregadas[id]
                return dao.messagingBinding(id)
            }

            suspend fun clienteTemBinding(clientId: String): Boolean {
                if (carregado || clientId in clientesIdsComBindingPrecarregados) {
                    return clientId in clientesComBinding
                }
                garantir()
                return clientId in clientesComBinding
            }

            suspend fun temOutraConversaAtivaDoCliente(clientId: String, grupo: Set<String>): Boolean {
                val ativos = when {
                    carregado -> bindingsAtivosPorCliente[clientId]
                    clientId in clientesComBindingsAtivosPrecarregados -> bindingsAtivosPorClientePrecarregados[clientId]
                    else -> dao.bindingsForClient(clientId)
                }
                return ativos.orEmpty().any { it.conversationId !in grupo }
            }

            fun aoApagarMarcador(id: String) {
                conversasPorIdPrecarregadas.remove(id)
                if (carregado) porId.remove(id)
            }

            suspend fun idsAindaBloqueadas(): Set<String> {
                garantir()
                return idsAindaBloqueadas
            }

            suspend fun chavesAindaBloqueadas(): Set<String> {
                garantir()
                return chavesAindaBloqueadas
            }

            suspend fun nascidas(chavesDoNome: Set<String>): List<MessagingBindingEntity> {
                garantir()
                val resultado = ArrayList<MessagingBindingEntity>()
                for (chave in chavesDoNome) {
                    nascidasBloqueadasPorChave[chave]?.let { resultado += it }
                }
                return resultado
            }

            fun aoDesbloquearNascida(nascida: MessagingBindingEntity) {
                val solta = nascida.copy(blocked = false, paused = false, invalidStreak = 0, pausedAt = 0L)
                if (nascida.conversationId in conversasIdsPrecarregados) {
                    conversasPorIdPrecarregadas[nascida.conversationId] = solta
                }
                val donoId = solta.clientId
                if (donoId != null && donoId in clientesComBindingsAtivosPrecarregados) {
                    val lista = bindingsAtivosPorClientePrecarregados.getOrPut(donoId) { ArrayList(1) }
                    if (lista.none { it.conversationId == solta.conversationId }) lista += solta
                }
                if (!carregado) return
                porId[nascida.conversationId] = solta
                val chave = contactNameKey(nascida.displayLabel)
                nascidasBloqueadasPorChave[chave]?.removeAll { it.conversationId == nascida.conversationId }
                if (donoId != null) {
                    val lista = bindingsAtivosPorCliente.getOrPut(donoId) { ArrayList(1) }
                    if (lista.none { it.conversationId == solta.conversationId }) lista += solta
                }
            }

            fun aoDesbloquearFotos(fotos: List<FotoBloqueio>) {
                for (foto in fotos) {
                    val id = foto.binding.conversationId
                    val anterior = (if (carregado) porId[id] else conversasPorIdPrecarregadas[id]) ?: continue
                    val restaurada = anterior.copy(
                        blocked = false,
                        paused = foto.binding.paused,
                        invalidStreak = foto.binding.invalidStreak,
                        pausedAt = foto.binding.pausedAt,
                    )
                    if (id in conversasIdsPrecarregados) {
                        conversasPorIdPrecarregadas[id] = restaurada
                    }
                    val donoId = restaurada.clientId
                    if (donoId != null && donoId in clientesComBindingsAtivosPrecarregados) {
                        val lista = bindingsAtivosPorClientePrecarregados.getOrPut(donoId) { ArrayList(1) }
                        if (lista.none { it.conversationId == id }) lista += restaurada
                    }
                    if (carregado) {
                        porId[id] = restaurada
                        idsAindaBloqueadas.remove(id)
                        if (donoId != null) {
                            val lista = bindingsAtivosPorCliente.getOrPut(donoId) { ArrayList(1) }
                            if (lista.none { it.conversationId == id }) lista += restaurada
                        }
                    }
                }
            }
        }

        private suspend fun desfazerBloqueios(snapshot: SnapshotBloqueios) {
            val marcadorDoNome = recibo.marcadores.associateBy { it.nomeContato }
            val fotosDoNome = recibo.bloqueios.groupBy { it.nomeContato }
            val desfechoDasConversas = desfazerConversasPorGrupo(fotosDoNome, snapshot)
            // Na ordem das linhas da tela de resultado. "Já estava bloqueado" nunca é desbloqueado.
            for (linha in recibo.linhas) {
                if (linha !is LinhaImportacao.Bloqueado || linha.jaEstava) continue
                val nome = linha.nome
                var voltou = false
                var seguiu = false
                val marcador = marcadorDoNome[nome]
                val atualMarcador = marcador?.let { snapshot.obterPorId(it.id) }
                val soApagaMarcador = marcador?.umNumeroSo == true && atualMarcador != null
                marcador?.let {
                    when (desfazerMarcador(it, atualMarcador, snapshot)) {
                        Desfecho.VOLTOU -> voltou = true
                        Desfecho.SEGUE -> seguiu = true
                        Desfecho.NADA -> Unit
                    }
                }
                when (desfechoDasConversas[nome] ?: Desfecho.NADA) {
                    Desfecho.VOLTOU -> voltou = true
                    Desfecho.SEGUE -> seguiu = true
                    Desfecho.NADA -> Unit
                }
                if (voltou && !seguiu && recibo.jaBloqueadasAoGravar.isNotEmpty()) {
                    val idsAindaBloqueadas = snapshot.idsAindaBloqueadas()
                    val chavesAindaBloqueadas = snapshot.chavesAindaBloqueadas()
                    val alcancadaSegue = recibo.jaBloqueadasAlcancadas[nome].orEmpty().any { it in idsAindaBloqueadas }
                    val peloNomeSegue = chavesDoMarcador(nome).any { it in chavesAindaBloqueadas }
                    if (alcancadaSegue || peloNomeSegue) seguiu = true
                }
                when {
                    // Um número só e a conversa dele segue bloqueada: apagar o marcador não faz ninguém voltar a ser atendido.
                    voltou && seguiu && !soApagaMarcador -> parciais += nome
                    seguiu -> seguem += nome
                    voltou -> desbloqueados += nome
                }
            }
        }

        private suspend fun desfazerMarcador(
            marcador: MarcadorGravado,
            atual: MessagingBindingEntity?,
            snapshot: SnapshotBloqueios,
        ): Desfecho {
            val chavesDoNome = chavesDoMarcador(marcador.nomeContato)
            var apagouMarcador = false
            if (atual != null) {
                // Antes de apagar: tem de ser mesmo um marcador, e o nome dele tem de ser o do contato.
                if (!isContactPreBlock(atual) || contactNameKey(atual.displayLabel) !in chavesDoNome) return Desfecho.SEGUE
                val tinhaVarios = dao.inboundEventCount(variosEventKey(marcador.id)) > 0
                if (executar) {
                    check(acoes.desbloquearMarcador(marcador.id)) { "marcador não apagado" }
                    snapshot.aoApagarMarcador(marcador.id)
                }
                apagouMarcador = true
                // Sem a marca `varios:`, o marcador ainda intacto não gerou conversa: apagar o marcador já desfaz tudo.
                if (!tinhaVarios) return Desfecho.VOLTOU
            }
            // O robô já transformou o marcador em conversa de verdade, nascida bloqueada (T8): é essa que se desbloqueia. Fora as que
            // esta importação bloqueou (têm foto) e qualquer conversa real que já estava bloqueada no início da importação (uma
            // conversa já bloqueada pelo rótulo de telefone pode ganhar o nome do contato depois e nunca pode ser solta).
            val nascidas = snapshot.nascidas(chavesDoNome)
            if (nascidas.isEmpty()) return if (apagouMarcador) Desfecho.VOLTOU else Desfecho.NADA
            // Duas conversas bloqueadas com o mesmo nome: não há como saber com segurança quais nasceram do marcador (a marca
            // `varios:` não registra cada conversa nascida). Desbloquear a errada solta o robô para quem a dona calou: com dúvida, nenhuma volta.
            if (nascidas.size > 1) return Desfecho.SEGUE
            val nascida = nascidas[0]
            if (executar && acoes.desbloquearDoDesfazer(listOf(nascida.conversationId), agoraMs) > 0) {
                snapshot.aoDesbloquearNascida(nascida)
            }
            return Desfecho.VOLTOU
        }

        /**
         * O que o desfazer faz com as conversas bloqueadas, por nome de contato. Os nomes que caem no MESMO cliente ou
         * compartilham conversa formam UM grupo (F2): "Marcos Pereira" e "Marcos Trabalho" são duas conversas de um cliente só, e
         * a regra de [ClientesAcoes] só deixa uma voltar se nenhuma outra conversa ativa do cliente ficou de fora do grupo. Dois
         * contatos marcados Bloquear que alcançaram o mesmo telefone compartilham a mesma conversa e precisam soltá-la uma vez só.
         * Aqui a prévia e o desfazer decidem o grupo inteiro de uma vez, pela mesma conta.
         */
        private suspend fun desfazerConversasPorGrupo(
            fotosDoNome: Map<String, List<BloqueioGravado>>,
            snapshot: SnapshotBloqueios,
        ): Map<String, Desfecho> {
            if (fotosDoNome.isEmpty()) return emptyMap()
            val grupos = LinkedHashSet<GrupoDeNomes>()
            val grupoPorCliente = HashMap<String, GrupoDeNomes>()
            val grupoPorConversa = HashMap<String, GrupoDeNomes>()
            for ((nome, bloqueios) in fotosDoNome) {
                val donos = bloqueios.mapNotNullTo(HashSet()) { it.foto.binding.clientId }
                val ids = bloqueios.mapTo(HashSet()) { it.foto.binding.conversationId }
                val ligados = LinkedHashSet<GrupoDeNomes>()
                for (dono in donos) grupoPorCliente[dono]?.let { ligados += it }
                for (id in ids) grupoPorConversa[id]?.let { ligados += it }
                val destino = if (ligados.isEmpty()) {
                    GrupoDeNomes().also { grupos += it }
                } else {
                    var maior = ligados.first()
                    for (candidato in ligados) {
                        if (candidato.clientes.size + candidato.conversas.size > maior.clientes.size + maior.conversas.size) {
                            maior = candidato
                        }
                    }
                    for (outro in ligados) {
                        if (outro === maior) continue
                        maior.nomes += outro.nomes
                        maior.clientes += outro.clientes
                        maior.conversas += outro.conversas
                        for (c in outro.clientes) grupoPorCliente[c] = maior
                        for (id in outro.conversas) grupoPorConversa[id] = maior
                        grupos.remove(outro)
                    }
                    maior
                }
                destino.nomes += nome
                destino.clientes += donos
                destino.conversas += ids
                for (c in donos) grupoPorCliente[c] = destino
                for (id in ids) grupoPorConversa[id] = destino
            }
            val desfechos = HashMap<String, Desfecho>()
            for (grupo in grupos) {
                val aindaBloqueadas = HashMap<String, List<FotoBloqueio>>()
                for (nome in grupo.nomes) {
                    val fotos = fotosDoNome.getValue(nome).map { it.foto }.filter { snapshot.obterPorId(it.binding.conversationId)?.blocked == true }
                    if (fotos.isNotEmpty()) aindaBloqueadas[nome] = fotos
                }
                val todas = aindaBloqueadas.values.flatten().distinctBy { it.binding.conversationId }
                val desfecho = desfazerConversas(todas, snapshot)
                for (nome in aindaBloqueadas.keys) desfechos[nome] = desfecho
            }
            return desfechos
        }

        private suspend fun podeVoltarPeloSnapshot(fotos: List<FotoBloqueio>, snapshot: SnapshotBloqueios): Boolean {
            if (fotos.isEmpty()) return false
            val grupo = fotos.mapTo(HashSet(fotos.size)) { it.binding.conversationId }
            if (grupo.size != fotos.size) return false
            for (foto in fotos) {
                val antes = foto.binding
                val atual = snapshot.obterPorId(antes.conversationId) ?: return false
                if (!atual.blocked || atual.automationSince != antes.automationSince || atual.clientId != antes.clientId) return false
                val clientId = antes.clientId ?: continue
                if (obterCliente(clientId) == null) return false
                if (snapshot.temOutraConversaAtivaDoCliente(clientId, grupo)) return false
            }
            return true
        }

        /**
         * As conversas que a importação bloqueou para UMA pessoa, ou para as pessoas de um mesmo cliente (ver
         * [desfazerConversasPorGrupo]): voltam juntas ou nenhuma (H5). A foto só volta se a conversa continua exatamente como o
         * bloqueio a deixou ([ClientesAcoes.podeDesfazerBloqueios]); senão a pessoa continua bloqueada. A pergunta de antes de
         * desfazer usa a MESMA regra, para não anunciar o que o desfazer vai recusar. Recebe só as que ainda estão bloqueadas.
         */
        private suspend fun desfazerConversas(fotos: List<FotoBloqueio>, snapshot: SnapshotBloqueios): Desfecho {
            if (fotos.isEmpty()) return Desfecho.NADA
            if (!podeVoltarPeloSnapshot(fotos, snapshot)) return Desfecho.SEGUE
            if (!executar) return Desfecho.VOLTOU
            return if (acoes.desfazerBloqueios(fotos, agoraMs)) {
                snapshot.aoDesbloquearFotos(fotos)
                Desfecho.VOLTOU
            } else {
                Desfecho.SEGUE
            }
        }
    }
}

/**
 * A entrada para a tela: monta o importador com a agenda de verdade (só leitura) e o aviso do celular. Quem chama guarda UMA
 * instância (o [ContatosFluxo] guarda uma por banco): a trava do duplo toque é por instância.
 */
internal fun importacaoDosContatos(
    context: android.content.Context,
    db: AppDatabase,
    onLeftWaiting: (String) -> Unit = {},
    io: CoroutineDispatcher = Dispatchers.IO,
    onCancelledConfirmations: suspend (clientId: String?, confirmations: List<OutboxEntity>) -> Unit = { _, _ -> },
): ContatosImportacao =
    ContatosImportacao(
        db,
        AndroidContatosFonte(context.applicationContext.contentResolver, io),
        onLeftWaiting = onLeftWaiting,
        io = io,
        onCancelledConfirmations = onCancelledConfirmations,
    )
