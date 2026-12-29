package com.barberflow.app.contatos

import com.barberflow.app.barbearia.digitsOnly
import com.barberflow.app.barbearia.hasCompletePhoneKey
import com.barberflow.app.barbearia.hasSearchTextLetter
import com.barberflow.app.barbearia.normalizeSearchText
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phoneMatchesDigitQuery
import com.barberflow.app.barbearia.phonesMatchForComparison
import com.barberflow.app.barbearia.preparePhoneSearchKey
import com.barberflow.app.clientesconversas.ehProvisorioDoRobo
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity

/** O que o app já sabe sobre um contato do celular. */
internal sealed interface Reconhecimento {
    /** O telefone do contato é o de um cliente que já está cadastrado. */
    data class JaECliente(val clientId: String) : Reconhecimento

    /**
     * O nome do contato (ou o telefone dele, quando o rótulo da conversa é só o número) é o de uma conversa do robô cujo
     * cliente ficou sem telefone (cadastrado pelo robô): salvar completa o telefone dele, em vez de criar outro cliente.
     */
    data class JaEClientePeloWhatsApp(val clientId: String) : Reconhecimento

    /** O nome do contato é o de uma conversa que já existe, mas ela não está ligada a um cliente sem telefone. */
    data class JaConversou(val bindingId: String) : Reconhecimento

    /** Nada disso: pode virar cliente novo ou ser bloqueado antes de escrever. */
    object Livre : Reconhecimento
}

/** Um contato com tudo o que a lista "Contatos do celular" precisa saber dele. */
internal data class ContatoReconhecido(
    val contato: ContatoCelular,
    val reconhecimento: Reconhecimento,
    /**
     * A conversa do robô deste contato (a de menor id, se houver várias), seja pelo nome ou pelo rótulo de telefone, seja qual for o
     * [reconhecimento]. É o que põe o contato no filtro "Já conversaram" e o que o bloqueio usa para bloquear a conversa
     * de verdade em vez de criar um marcador.
     */
    val conversaId: String?,
    /** Marcador de "bloquear antes de escrever" deste contato, se já existir. Não muda a categoria. */
    val marcadorId: String?,
    /** "2 com este nome": outro contato de outra pessoa tem o mesmo nome (mesmo nome e mesmo número único conta como uma pessoa). */
    val nomeRepetido: Boolean,
    /** "2 números": o contato tem mais de um número diferente. */
    val doisNumeros: Boolean,
    /**
     * O cadastro PROVISÓRIO que o robô criou para esta pessoa na primeira mensagem, quando não há dúvida de que é dela. Escolher Cliente
     * confirma ESTE cadastro em vez de criar outro: horário, conversa e pedido do barbeiro ficam onde estão.
     */
    val provisorioId: String? = null,
    /**
     * O único número do contato provado pelo rótulo de telefone da conversa (só em [Reconhecimento.JaEClientePeloWhatsApp]
     * reconhecido pelo rótulo): permite completar o telefone mesmo quando o contato também tem outro número (ex.: fixo).
     */
    val numeroDoRotulo: NumeroContato? = null,
) {
    val chave: String get() = contato.chave

    /** Bloquear é pelo nome que o WhatsApp mostra: com o nome repetido bloquearia os dois. Cliente continua liberado. */
    val bloquearLiberado: Boolean get() = !nomeRepetido
}

private const val SUFIXO = 8

private fun sufixoDaChave(key: String): String = key.takeLast(SUFIXO)

/**
 * Procura o cliente de menor id cujo telefone é o de algum número do contato, seguindo a mesma regra de [mesmoTelefone]
 * (quando os dois lados têm DDD — inclusive pelo número normalizado — só as formas com DDD se comparam; quando só um ou
 * nenhum tem DDD, todas as formas entram). Dois telefones com 8+ dígitos só combinam se a chave de comparação termina nos
 * mesmos 8 dígitos; por isso os baldes por sufixo (separando clientes com e sem DDD) poupam comparações com o mesmo
 * resultado de varrer todos os clientes com [mesmoTelefone].
 */
private class ProcuraPorTelefone(clientes: List<ClientEntity>) {
    private val comDddPorSufixo = HashMap<String, MutableList<ClientEntity>>()
    private val semDddPorSufixo = HashMap<String, MutableList<ClientEntity>>()
    private val curtos = ArrayList<ClientEntity>()

    init {
        for (cliente in clientes.sortedBy { it.id }) {
            if (cliente.phone.isBlank()) continue
            val key = phoneComparisonKey(cliente.phone)
            if (key.isEmpty()) continue
            when {
                key.length < SUFIXO -> curtos += cliente
                hasCompletePhoneKey(cliente.phone) -> comDddPorSufixo.getOrPut(sufixoDaChave(key)) { ArrayList() } += cliente
                else -> semDddPorSufixo.getOrPut(sufixoDaChave(key)) { ArrayList() } += cliente
            }
        }
    }

    /** [exceto]: o provisório desta mesma pessoa, que não conta como "já é cliente". */
    fun cliente(contato: ContatoCelular, exceto: String? = null): ClientEntity? {
        var melhor: ClientEntity? = null
        fun conferir(candidatos: List<ClientEntity>?, forma: String) {
            if (candidatos == null) return
            for (cliente in candidatos) {
                if (cliente.id == exceto) continue
                val atual = melhor
                if (atual != null && atual.id <= cliente.id) break
                if (phonesMatchForComparison(cliente.phone, forma)) {
                    melhor = cliente
                    break
                }
            }
        }
        for (numero in contato.numeros) {
            val formas = numero.formasParaComparar()
            if (formas.isEmpty()) continue
            val numeroTemDdd = formas.any(::hasCompletePhoneKey)
            for (forma in formas) {
                val key = phoneComparisonKey(forma)
                if (key.isEmpty()) continue
                if (key.length < SUFIXO) {
                    conferir(curtos, forma)
                } else {
                    val sufixo = sufixoDaChave(key)
                    if (!numeroTemDdd || hasCompletePhoneKey(forma)) {
                        conferir(comDddPorSufixo[sufixo], forma)
                    }
                    conferir(semDddPorSufixo[sufixo], forma)
                }
            }
        }
        return melhor
    }
}

private class CasamentoPorRotulo(
    val cliente: ClientEntity,
    val conversaId: String,
    /** O único número distinto do contato provado pelo rótulo (nulo se dois números casam ou há dúvida). */
    val numeroUnico: NumeroContato?,
)

/**
 * Procura o único cliente (confirmado sem telefone, ou provisório do robô com uma conversa só e telefone compatível) dono de
 * TODAS as conversas reais cujo rótulo é um telefone com DDD igual a algum número do contato ([mesmoTelefoneSemDuvidaDeDdd]),
 * desde que nenhum outro contato da agenda com nome diferente tenha o mesmo número ([mesmoTelefone]). Os índices por sufixo só
 * são montados quando há ao menos uma conversa elegível, evitando varrer conversas ou a agenda por contato.
 */
private class ProcuraPorRotuloDeTelefone private constructor(
    private val conversasPorSufixo: Map<String, List<Pair<MessagingBindingEntity, NumeroContato>>>,
    private val clientesPorId: Map<String, ClientEntity>,
    private val contatosComDddPorSufixo: Map<String, Map<String, List<NumeroContato>>>,
    private val contatosSemDddPorSufixo: Map<String, Map<String, List<NumeroContato>>>,
    private val contatosCurtosPorNome: Map<String, List<NumeroContato>>,
) {
    fun buscar(
        contato: ContatoCelular,
        chaveDoNome: String,
        conversasPorCliente: Map<String?, Int>,
        grupoTemTelefone: (String) -> Boolean,
    ): CasamentoPorRotulo? {
        var donoId: String? = null
        var menorConversaId: String? = null
        var numerosCasados: MutableList<NumeroContato>? = null
        for (numero in contato.numeros) {
            if (!numero.temDdd()) continue
            var numeroCasou = false
            for (forma in numero.formasParaComparar()) {
                if (!hasCompletePhoneKey(forma)) continue
                val key = phoneComparisonKey(forma)
                val candidatas = conversasPorSufixo[sufixoDaChave(key)] ?: continue
                for ((conversa, numeroDaConversa) in candidatas) {
                    if (!mesmoTelefoneSemDuvidaDeDdd(numero, numeroDaConversa)) continue
                    val clientId = conversa.clientId ?: return null
                    if (donoId != null && donoId != clientId) return null
                    donoId = clientId
                    if (menorConversaId == null || conversa.conversationId < menorConversaId) {
                        menorConversaId = conversa.conversationId
                    }
                    numeroCasou = true
                }
            }
            if (numeroCasou) {
                (numerosCasados ?: ArrayList<NumeroContato>(1).also { numerosCasados = it }) += numero
            }
        }
        val id = donoId ?: return null
        val conversaId = menorConversaId ?: return null
        val dono = clientesPorId[id] ?: return null
        val ehConfirmadoSemTelefone = dono.nameConfirmed && dono.phone.isBlank() && !dono.ehProvisorioDoRobo()
        val ehProvisorioElegivel = dono.ehProvisorioDoRobo() &&
            conversasPorCliente[dono.id] == 1 &&
            (dono.phone.isBlank() || grupoTemTelefone(dono.phone))
        if (!ehConfirmadoSemTelefone && !ehProvisorioElegivel) return null
        val casados = numerosCasados ?: return null
        if (casados.any { outroContatoComMesmoNumero(it, chaveDoNome) }) return null
        val distintos = ArrayList<NumeroContato>(casados.size)
        for (numero in casados) juntarNumero(distintos, numero)
        val candidatoUnico = distintos.singleOrNull()
        val numeroUnico = candidatoUnico?.takeIf { unico ->
            // Outro número distinto do contato (ex.: sem DDD) batendo com algum rótulo de conversa tira a unicidade da prova.
            contato.numeros.none { outro -> !mesmoTelefone(outro, unico) && bateComAlgumaConversa(outro) }
        }
        return CasamentoPorRotulo(dono, conversaId, numeroUnico)
    }

    private fun bateComAlgumaConversa(numero: NumeroContato): Boolean {
        for (forma in numero.formasParaComparar()) {
            val key = phoneComparisonKey(forma)
            if (key.length < SUFIXO) continue
            val candidatas = conversasPorSufixo[sufixoDaChave(key)] ?: continue
            if (candidatas.any { (_, numeroDaConversa) -> mesmoTelefone(numero, numeroDaConversa) }) return true
        }
        return false
    }

    private fun outroContatoComMesmoNumero(numero: NumeroContato, chaveDoNome: String): Boolean {
        fun bate(candidatosPorNome: Map<String, List<NumeroContato>>?): Boolean {
            if (candidatosPorNome == null || candidatosPorNome.isEmpty()) return false
            if (candidatosPorNome.size == 1 && chaveDoNome in candidatosPorNome) return false
            for ((outraChave, numerosDaOutra) in candidatosPorNome) {
                if (outraChave == chaveDoNome) continue
                if (numerosDaOutra.any { mesmoTelefone(numero, it) }) return true
            }
            return false
        }
        for (forma in numero.formasParaComparar()) {
            val key = phoneComparisonKey(forma)
            if (key.isEmpty()) continue
            if (key.length < SUFIXO) {
                if (bate(contatosCurtosPorNome)) return true
            } else {
                val sufixo = sufixoDaChave(key)
                if (hasCompletePhoneKey(forma) && bate(contatosComDddPorSufixo[sufixo])) return true
                if (bate(contatosSemDddPorSufixo[sufixo])) return true
            }
        }
        return false
    }

    companion object {
        fun seElegivel(
            contatos: List<ContatoCelular>,
            clientesPorId: Map<String, ClientEntity>,
            conversas: List<MessagingBindingEntity>,
            chaveDe: (String) -> String,
        ): ProcuraPorRotuloDeTelefone? {
            var temElegivel = false
            val comTelefone = ArrayList<Pair<MessagingBindingEntity, NumeroContato>>()
            for (conversa in conversas) {
                if (isContactPreBlock(conversa)) continue
                val numero = telefonesComDddDaConversa(conversa.displayLabel).firstOrNull() ?: continue
                // Guarda TODAS as conversas reais com telefone com DDD (inclusive sem cliente ou de outro) para detectar conflito.
                comTelefone += conversa to numero
                if (!temElegivel) {
                    val dono = conversa.clientId?.let { clientesPorId[it] }
                    if (dono != null && (dono.ehProvisorioDoRobo() || (dono.nameConfirmed && dono.phone.isBlank()))) {
                        temElegivel = true
                    }
                }
            }
            if (!temElegivel) return null

            val conversasPorSufixo = HashMap<String, MutableList<Pair<MessagingBindingEntity, NumeroContato>>>(comTelefone.size)
            for (par in comTelefone) {
                if (hasCompletePhoneKey(par.second.numero)) {
                    val key = phoneComparisonKey(par.second.numero)
                    conversasPorSufixo.getOrPut(sufixoDaChave(key)) { ArrayList(1) } += par
                }
            }

            val comDdd = HashMap<String, HashMap<String, MutableList<NumeroContato>>>()
            val semDdd = HashMap<String, HashMap<String, MutableList<NumeroContato>>>()
            val curtos = HashMap<String, MutableList<NumeroContato>>()
            for (contato in contatos) {
                val chaveDoNome = chaveDe(contato.nome)
                for (numero in contato.numeros) {
                    val formas = numero.formasParaComparar()
                    if (formas.isEmpty()) continue
                    val temDdd = numero.temDdd()
                    for (forma in formas) {
                        val key = phoneComparisonKey(forma)
                        if (key.isEmpty()) continue
                        when {
                            temDdd && hasCompletePhoneKey(forma) -> {
                                val lista = comDdd
                                    .getOrPut(sufixoDaChave(key)) { HashMap(2) }
                                    .getOrPut(chaveDoNome) { ArrayList(1) }
                                if (lista.lastOrNull() !== numero) lista += numero
                            }
                            !temDdd && key.length >= SUFIXO -> {
                                val lista = semDdd
                                    .getOrPut(sufixoDaChave(key)) { HashMap(2) }
                                    .getOrPut(chaveDoNome) { ArrayList(1) }
                                if (lista.lastOrNull() !== numero) lista += numero
                            }
                            !temDdd -> {
                                val lista = curtos.getOrPut(chaveDoNome) { ArrayList(1) }
                                if (lista.lastOrNull() !== numero) lista += numero
                            }
                        }
                    }
                }
            }

            return ProcuraPorRotuloDeTelefone(conversasPorSufixo, clientesPorId, comDdd, semDdd, curtos)
        }
    }
}

private class ChavesSemDuvidaDeDdd(
    val temDdd: Boolean,
    val chave1: String?,
    val chave2: String?,
) {
    fun contem(chave: String): Boolean = chave == chave1 || chave == chave2
}

/**
 * Extrai as chaves canônicas de equivalência de [numero] para [mesmoTelefoneSemDuvidaDeDdd]: quando os dois lados têm
 * o mesmo `temDdd` (ambos com [hasCompletePhoneKey] verdadeiro ou ambos falso), `phonesMatchForComparison` reduz-se à
 * igualdade exata da chave canônica (estrangeiro por `foreignComparisonDigits`, brasileiro por `phoneKey`).
 */
private fun chavesSemDuvidaDeDdd(numero: NumeroContato): ChavesSemDuvidaDeDdd {
    val formas = numero.formasParaComparar()
    if (formas.isEmpty()) return ChavesSemDuvidaDeDdd(false, null, null)
    var temDdd = false
    var completa0 = false
    var completa1 = false
    var c0: String? = null
    var c1: String? = null
    for (i in formas.indices) {
        val forma = formas[i]
        val prepared = preparePhoneSearchKey(forma) ?: continue
        val canon = when {
            prepared.isForeign -> "F:${prepared.foreignComparisonDigits}"
            prepared.phoneKey.isNotEmpty() -> "B:${prepared.phoneKey}"
            else -> null
        } ?: continue
        val completa = hasCompletePhoneKey(forma)
        if (completa) temDdd = true
        if (i == 0) {
            completa0 = completa
            c0 = canon
        } else {
            completa1 = completa
            c1 = canon
        }
    }
    val k0 = if (!temDdd || completa0) c0 else null
    val k1 = if (!temDdd || completa1) c1 else null
    return when {
        k0 == null -> ChavesSemDuvidaDeDdd(temDdd, k1, null)
        k1 == null || k1 == k0 -> ChavesSemDuvidaDeDdd(temDdd, k0, null)
        else -> ChavesSemDuvidaDeDdd(temDdd, k0, k1)
    }
}

/**
 * Todos os [contatos] (de um mesmo nome) contam como UMA pessoa: se há mais de um, todos têm exatamente um número e é o mesmo
 * telefone entre todos, comparado par a par com [mesmoTelefoneSemDuvidaDeDdd]. Qualquer outro caso (números diferentes, algum
 * contato com dois números ou sem número, ou um sem DDD contra outro com DDD) devolve falso.
 *
 * Como cada número tem no máximo 2 chaves canônicas sob o mesmo `temDdd`, uma família de conjuntos de tamanho 1 ou 2 tem
 * interseção não-vazia dois a dois se e somente se existe uma chave comum a todos OU todos têm tamanho 2 e a união tem 3
 * chaves (triângulo), permitindo decidir em O(k) preservando 100% da semântica par a par.
 */
internal fun saoMesmaPessoa(contatos: List<ContatoCelular>): Boolean {
    if (contatos.isEmpty()) return false
    if (contatos.size == 1) return true
    val primeiro = contatos[0].numeros.singleOrNull() ?: return false
    val base = chavesSemDuvidaDeDdd(primeiro)
    val baseChave1 = base.chave1 ?: return false
    var comum1: String? = baseChave1
    var comum2: String? = base.chave2
    var todosDois = base.chave2 != null
    var uniao: HashSet<String>? = null
    for (i in 1 until contatos.size) {
        val numero = contatos[i].numeros.singleOrNull() ?: return false
        val atual = chavesSemDuvidaDeDdd(numero)
        if (atual.temDdd != base.temDdd) return false
        val atualChave1 = atual.chave1 ?: return false
        if (comum1 != null && !atual.contem(comum1)) comum1 = null
        if (comum2 != null && !atual.contem(comum2)) comum2 = null
        val atualChave2 = atual.chave2
        if (atualChave2 == null) {
            todosDois = false
        } else if (todosDois) {
            val conjunto = uniao ?: HashSet<String>(4).also {
                it += baseChave1
                base.chave2?.let { c2 -> it += c2 }
                uniao = it
            }
            if (conjunto.size <= 3) {
                conjunto += atualChave1
                conjunto += atualChave2
            }
        }
        if (comum1 == null && comum2 == null && (!todosDois || (uniao?.size ?: 0) > 3)) return false
    }
    return comum1 != null || comum2 != null || (todosDois && uniao?.size == 3)
}

/**
 * Cruza os contatos do celular com os clientes e as conversas do robô. Função pura: nada de banco, relógio ou tela.
 * A lista volta na mesma ordem dos [contatos].
 *
 * - Telefone igual ao de um cliente: [Reconhecimento.JaECliente] (vale mesmo que o nome seja outro).
 * - Senão, nome igual ao de uma conversa de cliente sem telefone: [Reconhecimento.JaEClientePeloWhatsApp], mas só quando o
 *   nome é de UM contato só e a conversa leva a UM cliente só. Com dúvida, nunca liga: um telefone no cliente errado
 *   não se percebe depois.
 * - Senão, nome igual ao de uma conversa: [Reconhecimento.JaConversou]. Vale também para quem só tem o cadastro PROVISÓRIO do robô
 *   (primeira mensagem, nome não confirmado): em Clientes ele "não é cliente" (D3), então aqui é a dona quem escolhe. Tratá-lo como
 *   cliente gravava o telefone nele sem ninguém marcar a linha.
 * - Senão, sem conversa com o nome do contato e com a agenda inteira ([truncado] falso), telefone do contato igual ao rótulo de telefone com DDD de conversa real de um
 *   único cliente ([mesmoTelefoneSemDuvidaDeDdd]), sem dúvida (nome do contato não repetido, todas as conversas reais casadas
 *   são desse cliente e nenhum outro contato da agenda com nome diferente tem o mesmo número):
 *   - se confirmado e sem telefone: [Reconhecimento.JaEClientePeloWhatsApp];
 *   - se provisório do robô (uma conversa real só e telefone compatível): [Reconhecimento.JaConversou] com [ContatoReconhecido.provisorioId]
 *     (continua com escolha na lista por D3, mas já entra em "Já conversaram" e aproveita o cadastro ao virar Cliente).
 * - Senão: [Reconhecimento.Livre].
 *
 * Nomes que não servem para reconhecer (vazio, "Conversa", começando com "~", com cara de número) nunca casam pelo nome; rótulo
 * com cara de número de telefone com DDD só pode casar no passo acima. Marcador de "bloquear antes de escrever" não é conversa.
 * Comparação de nome ignora maiúscula, espaço e marcas invisíveis, mas não tira acento (veja [contactNameKey]).
 */
internal fun reconhecerContatos(
    contatos: List<ContatoCelular>,
    clientes: List<ClientEntity>,
    conversas: List<MessagingBindingEntity>,
    truncado: Boolean,
): List<ContatoReconhecido> {
    // Cada nome é normalizado uma vez só (com o mesmo corte em 120 chars dos rótulos gravados).
    val chavesPorNome = HashMap<String, String>()
    fun chaveDe(nome: String): String = chavesPorNome.getOrPut(nome) { contactNameKey120(nome) }
    val clientesPorId = clientes.associateBy { it.id }
    val porTelefone = ProcuraPorTelefone(clientes)
    // Agenda cortada pode deixar de fora outro contato com o mesmo número: a prova pelo rótulo de telefone deixa de valer.
    val porRotuloDeTelefone = if (truncado) null else ProcuraPorRotuloDeTelefone.seElegivel(contatos, clientesPorId, conversas) { chaveDe(it) }
    val conversasPorNome: Map<String, List<MessagingBindingEntity>> = conversas
        .filter { !isContactPreBlock(it) && isMatchableLabel(it.displayLabel) }
        .groupBy { chaveDe(it.displayLabel) }
        .mapValues { (_, lista) -> lista.sortedBy { it.conversationId } }
    val marcadoresPorId: Map<String, MessagingBindingEntity> = conversas.filter { isContactPreBlock(it) }.associateBy { it.conversationId }
    val chavesColididas: Set<String> = contatos.groupingBy { it.chave }.eachCount().filterValues { it > 1 }.keys
    val marcadoresPorCliente = HashMap<String, String>()
    val marcadoresPorNome = HashMap<String, String>()
    for (conversa in conversas) {
        if (!isContactPreBlock(conversa)) continue
        if (isMatchableLabel(conversa.displayLabel)) {
            val key = chaveDe(conversa.displayLabel)
            val existentePorNome = marcadoresPorNome[key]
            if (existentePorNome == null || conversa.conversationId < existentePorNome) {
                marcadoresPorNome[key] = conversa.conversationId
            }
        }
        val cid = conversa.clientId ?: continue
        val existente = marcadoresPorCliente[cid]
        if (existente == null || conversa.conversationId < existente) marcadoresPorCliente[cid] = conversa.conversationId
    }
    fun marcadorDaChave(alvo: ContatoCelular, chaveNome: String, clienteId: String?): String? {
        val id = preBlockId(alvo.chave)
        val marcador = marcadoresPorId[id] ?: return null
        if (alvo.chave !in chavesColididas) return id
        val mesmoCliente = marcador.clientId != null && marcador.clientId == clienteId
        val mesmoNome = marcador.clientId == null && isMatchableLabel(alvo.nome) && chaveDe(marcador.displayLabel) == chaveNome
        return if (mesmoCliente || mesmoNome) id else null
    }
    val conversasPorCliente: Map<String?, Int> = conversas
        .filter { !isContactPreBlock(it) }
        .groupingBy { it.clientId }
        .eachCount()
    val contatosPorNome: Map<String, List<ContatoCelular>> = contatos.groupBy { chaveDe(it.nome) }
    val nomesRepetidos: Set<String> = contatosPorNome.filterValues { !saoMesmaPessoa(it) }.keys
    val donoUnicoDasConversasPorNome: Map<String, ClientEntity?> = conversasPorNome.mapValues { (_, lista) ->
        val primeiroId = lista.first().clientId
        if (primeiroId != null && lista.all { it.clientId == primeiroId }) clientesPorId[primeiroId] else null
    }
    val grupoTemTelefoneCache = HashMap<Pair<String, String>, Boolean>()
    fun grupoTemOTelefone(chaveDoNome: String, grupo: List<ContatoCelular>, telefone: String): Boolean =
        grupoTemTelefoneCache.getOrPut(chaveDoNome to telefone) {
            val alvo = NumeroContato(telefone, null, 0, null)
            grupo.all { c -> c.numeros.any { mesmoTelefone(it, alvo) } }
        }
    val marcadorDoGrupoCache = HashMap<Pair<String, String?>, String>()
    fun marcadorDoGrupo(chaveDoNome: String, grupo: List<ContatoCelular>, clienteDoContato: String?): String? {
        val chaveCache = chaveDoNome to clienteDoContato
        val emCache = marcadorDoGrupoCache[chaveCache]
        if (emCache != null) return emCache.ifEmpty { null }
        val encontrado = grupo.firstNotNullOfOrNull { marcadorDaChave(it, chaveDoNome, clienteDoContato) }
        marcadorDoGrupoCache[chaveCache] = encontrado ?: ""
        return encontrado
    }

    return contatos.map { contato ->
        val chaveDoNome = chaveDe(contato.nome)
        val grupo = contatosPorNome.getValue(chaveDoNome)
        val repetido = chaveDoNome in nomesRepetidos
        val conversasDoNome = if (isMatchableLabel(contato.nome)) conversasPorNome[chaveDoNome].orEmpty() else emptyList()
        val casamentoPorRotulo = if (!repetido && conversasDoNome.isEmpty()) {
            porRotuloDeTelefone?.buscar(contato, chaveDoNome, conversasPorCliente) { telefone ->
                grupoTemOTelefone(chaveDoNome, grupo, telefone)
            }
        } else {
            null
        }
        val provisorio = if (repetido) null else {
            val candidato = conversasDoNome.singleOrNull()?.clientId?.let { clientesPorId[it] }
                ?: casamentoPorRotulo?.cliente?.takeIf { it.ehProvisorioDoRobo() }
            candidato?.takeIf {
                it.ehProvisorioDoRobo() &&
                    conversasPorCliente[it.id] == 1 &&
                    (it.phone.isBlank() || grupoTemOTelefone(chaveDoNome, grupo, it.phone))
            }
        }
        val porTelefoneCliente = porTelefone.cliente(contato, exceto = provisorio?.id)
        val reconhecimento: Reconhecimento = when {
            porTelefoneCliente != null -> Reconhecimento.JaECliente(porTelefoneCliente.id)
            conversasDoNome.isEmpty() -> when {
                casamentoPorRotulo == null -> Reconhecimento.Livre
                casamentoPorRotulo.cliente.ehProvisorioDoRobo() -> Reconhecimento.JaConversou(casamentoPorRotulo.conversaId)
                else -> Reconhecimento.JaEClientePeloWhatsApp(casamentoPorRotulo.cliente.id)
            }
            else -> {
                val dono = donoUnicoDasConversasPorNome[chaveDoNome]
                if (!repetido && dono != null && dono.phone.isBlank() && !dono.ehProvisorioDoRobo()) {
                    Reconhecimento.JaEClientePeloWhatsApp(dono.id)
                } else {
                    Reconhecimento.JaConversou(conversasDoNome.first().conversationId)
                }
            }
        }
        val clienteDoContato = when (reconhecimento) {
            is Reconhecimento.JaECliente -> reconhecimento.clientId
            is Reconhecimento.JaEClientePeloWhatsApp -> reconhecimento.clientId
            is Reconhecimento.JaConversou -> provisorio?.id
            Reconhecimento.Livre -> null
        }
        val marcadorId = if (marcadoresPorId.isEmpty()) null else {
            marcadorDaChave(contato, chaveDoNome, clienteDoContato)
                ?: (if (!repetido && grupo.size > 1) marcadorDoGrupo(chaveDoNome, grupo, clienteDoContato) else null)
                ?: clienteDoContato?.let { preBlockId("cliente:$it").takeIf { id -> id in marcadoresPorId } ?: marcadoresPorCliente[it] }
                // Só pelo nome, o marcador pode ser de um homônimo: com conversa ainda atendida, "Já está bloqueado" seria falso.
                ?: (if (isMatchableLabel(contato.nome)) marcadoresPorNome[chaveDoNome] else null)?.takeIf {
                    repetido || (conversasDoNome.none { !it.blocked } &&
                        conversas.none { it.conversationId == casamentoPorRotulo?.conversaId && !it.blocked })
                }
        }
        ContatoReconhecido(
            contato = contato,
            reconhecimento = reconhecimento,
            conversaId = conversasDoNome.firstOrNull()?.conversationId
                ?: casamentoPorRotulo?.conversaId.takeIf { reconhecimento !is Reconhecimento.JaECliente },
            marcadorId = marcadorId,
            nomeRepetido = repetido,
            doisNumeros = numerosDiferentes(contato) > 1,
            provisorioId = provisorio?.id.takeIf { reconhecimento is Reconhecimento.JaConversou },
            numeroDoRotulo = casamentoPorRotulo?.numeroUnico.takeIf { reconhecimento is Reconhecimento.JaEClientePeloWhatsApp },
        )
    }
}

/** Quantos telefones diferentes o contato tem (o mesmo telefone com e sem DDD, +55 ou operadora conta uma vez). */
private fun numerosDiferentes(contato: ContatoCelular): Int {
    val lista = ArrayList<NumeroContato>(contato.numeros.size)
    for (numero in contato.numeros) juntarNumero(lista, numero)
    return lista.size
}

/** Os números nas abas da lista. Todos e Já conversaram acompanham a busca; Escolhidos não (09b). */
internal data class ContatosContagens(val todos: Int, val jaConversaram: Int, val escolhidos: Int)

/** Contatos que a busca deixa passar: pelo nome (sem acento nem maiúscula) ou pelo número (com ou sem máscara, +55 ou 9º dígito). */
internal fun buscarContatos(lista: List<ContatoReconhecido>, busca: String): List<ContatoReconhecido> {
    val termoNormalizado = normalizeSearchText(busca)
    if (termoNormalizado.isEmpty()) return lista
    val porDigitos = digitsOnly(busca).isNotEmpty() && !hasSearchTextLetter(termoNormalizado)
    return lista.filter { item ->
        normalizeSearchText(item.contato.nome).contains(termoNormalizado) ||
            item.contato.numeros.any { numero ->
                normalizeSearchText(numero.numero).contains(termoNormalizado) ||
                    (porDigitos && phoneMatchesDigitQuery(numero.numero, busca))
            }
    }
}

/**
 * Índice em memória para repetir buscas na mesma [lista] sem renormalizar nomes e telefones a cada tecla digitada.
 * Mantém a mesma regra de [buscarContatos].
 */
internal class IndiceBuscaContatos(private val lista: List<ContatoReconhecido>) {
    private class Entrada(
        val item: ContatoReconhecido,
        val nomeNormalizado: String,
        val numerosNormalizados: List<String>,
    ) {
        fun casa(termoNormalizado: String, busca: String, porDigitos: Boolean): Boolean {
            if (nomeNormalizado.contains(termoNormalizado)) return true
            val numeros = item.contato.numeros
            for (i in numeros.indices) {
                if (numerosNormalizados[i].contains(termoNormalizado)) return true
                if (porDigitos && phoneMatchesDigitQuery(numeros[i].numero, busca)) return true
            }
            return false
        }
    }

    private val entradas: List<Entrada> = lista.map { item ->
        Entrada(
            item = item,
            nomeNormalizado = normalizeSearchText(item.contato.nome),
            numerosNormalizados = item.contato.numeros.map { normalizeSearchText(it.numero) },
        )
    }

    fun buscar(busca: String): List<ContatoReconhecido> {
        val termoNormalizado = normalizeSearchText(busca)
        if (termoNormalizado.isEmpty()) return lista
        val porDigitos = digitsOnly(busca).isNotEmpty() && !hasSearchTextLetter(termoNormalizado)
        val resultado = ArrayList<ContatoReconhecido>()
        for (entrada in entradas) {
            if (entrada.casa(termoNormalizado, busca, porDigitos)) resultado += entrada.item
        }
        return resultado
    }
}

/**
 * [escolhidos] são as chaves ([ContatoCelular.chave]) que o dono marcou. Marca de contato que sumiu dos contatos não conta.
 */
internal fun contagensContatos(lista: List<ContatoReconhecido>, busca: String, escolhidos: Set<String>): ContatosContagens {
    val passam = buscarContatos(lista, busca)
    return ContatosContagens(
        todos = passam.size,
        jaConversaram = passam.count { it.conversaId != null },
        escolhidos = lista.count { it.chave in escolhidos },
    )
}
