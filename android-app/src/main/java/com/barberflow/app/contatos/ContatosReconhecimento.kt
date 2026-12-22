package com.barberflow.app.contatos

import com.barberflow.app.barbearia.digitsOnly
import com.barberflow.app.barbearia.normalizeSearchText
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phoneMatchesDigitQuery
import com.barberflow.app.barbearia.phonesMatchForComparison
import com.barberflow.app.clientesconversas.ehProvisorioDoRobo
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity

/** O que o app já sabe sobre um contato do celular. */
internal sealed interface Reconhecimento {
    /** O telefone do contato é o de um cliente que já está cadastrado. */
    data class JaECliente(val clientId: String) : Reconhecimento

    /**
     * O nome do contato é o de uma conversa do robô cujo cliente ficou sem telefone (cadastrado pelo robô): salvar completa
     * o telefone dele, em vez de criar outro cliente.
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
     * A conversa do robô que tem o nome deste contato (a de menor id, se houver várias), seja qual for o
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
) {
    val chave: String get() = contato.chave

    /** Bloquear é pelo nome que o WhatsApp mostra: com o nome repetido bloquearia os dois. Cliente continua liberado. */
    val bloquearLiberado: Boolean get() = !nomeRepetido
}

private const val SUFIXO = 8
private const val DIGITOS_COM_DDD = 10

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
                key.length >= DIGITOS_COM_DDD -> comDddPorSufixo.getOrPut(sufixoDaChave(key)) { ArrayList() } += cliente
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
            val numeroTemDdd = formas.any { phoneComparisonKey(it).length >= DIGITOS_COM_DDD }
            for (forma in formas) {
                val key = phoneComparisonKey(forma)
                if (key.isEmpty()) continue
                if (key.length < SUFIXO) {
                    conferir(curtos, forma)
                } else {
                    val sufixo = sufixoDaChave(key)
                    if (!numeroTemDdd || key.length >= DIGITOS_COM_DDD) {
                        conferir(comDddPorSufixo[sufixo], forma)
                    }
                    conferir(semDddPorSufixo[sufixo], forma)
                }
            }
        }
        return melhor
    }
}

/**
 * Todos os [contatos] (de um mesmo nome) contam como UMA pessoa: se há mais de um, todos têm exatamente um número e é o mesmo
 * telefone entre todos, comparado par a par com [mesmoTelefoneSemDuvidaDeDdd]. Qualquer outro caso (números diferentes, algum
 * contato com dois números ou sem número, ou um sem DDD contra outro com DDD) devolve falso.
 */
internal fun saoMesmaPessoa(contatos: List<ContatoCelular>): Boolean {
    if (contatos.isEmpty()) return false
    if (contatos.size == 1) return true
    val unicos = contatos.map { it.numeros.singleOrNull() ?: return false }
    for (i in unicos.indices) {
        for (j in i + 1 until unicos.size) {
            if (!mesmoTelefoneSemDuvidaDeDdd(unicos[i], unicos[j])) return false
        }
    }
    return true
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
 * - Senão: [Reconhecimento.Livre].
 *
 * Nomes que não servem para reconhecer (vazio, "Conversa", começando com "~", com cara de número) nunca casam. Marcador
 * de "bloquear antes de escrever" não é conversa. Comparação de nome ignora maiúscula, espaço e marcas invisíveis, mas
 * não tira acento (veja [contactNameKey]).
 */
internal fun reconhecerContatos(
    contatos: List<ContatoCelular>,
    clientes: List<ClientEntity>,
    conversas: List<MessagingBindingEntity>,
): List<ContatoReconhecido> {
    // Cada nome é normalizado uma vez só.
    val chavesPorNome = HashMap<String, String>()
    fun chaveDe(nome: String): String = chavesPorNome.getOrPut(nome) { contactNameKey(nome) }
    val clientesPorId = clientes.associateBy { it.id }
    val porTelefone = ProcuraPorTelefone(clientes)
    val conversasPorNome: Map<String, List<MessagingBindingEntity>> = conversas
        .filter { !isContactPreBlock(it) && isMatchableLabel(it.displayLabel) }
        .groupBy { chaveDe(it.displayLabel) }
        .mapValues { (_, lista) -> lista.sortedBy { it.conversationId } }
    val marcadores: Set<String> = conversas.filter { isContactPreBlock(it) }.map { it.conversationId }.toSet()
    val conversasPorCliente: Map<String?, Int> = conversas.groupingBy { it.clientId }.eachCount()
    val contatosPorNome: Map<String, List<ContatoCelular>> = contatos.groupBy { chaveDe(it.nome) }
    val nomesRepetidos: Set<String> = contatosPorNome.filterValues { !saoMesmaPessoa(it) }.keys

    return contatos.map { contato ->
        val chaveDoNome = chaveDe(contato.nome)
        val grupo = contatosPorNome.getValue(chaveDoNome)
        val repetido = chaveDoNome in nomesRepetidos
        val conversasDoNome = if (isMatchableLabel(contato.nome)) conversasPorNome[chaveDoNome].orEmpty() else emptyList()
        val provisorio = if (repetido) null else {
            conversasDoNome.singleOrNull()?.clientId?.let { clientesPorId[it] }
                ?.takeIf { it.ehProvisorioDoRobo() && conversasPorCliente[it.id] == 1 && (it.phone.isBlank() || grupo.all { c -> c.temOTelefone(it.phone) }) }
        }
        val porTelefoneCliente = porTelefone.cliente(contato, exceto = provisorio?.id)
        val reconhecimento: Reconhecimento = when {
            porTelefoneCliente != null -> Reconhecimento.JaECliente(porTelefoneCliente.id)
            conversasDoNome.isEmpty() -> Reconhecimento.Livre
            else -> {
                val donos = conversasDoNome.map { it.clientId }.toSet()
                val dono = donos.singleOrNull()?.let { clientesPorId[it] }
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
            else -> null
        }
        val marcadorId = if (marcadores.isEmpty()) null else {
            preBlockId(contato.chave).takeIf { it in marcadores }
                ?: (if (!repetido && grupo.size > 1) grupo.firstNotNullOfOrNull { preBlockId(it.chave).takeIf { id -> id in marcadores } } else null)
                ?: clienteDoContato?.let { preBlockId("cliente:$it").takeIf { id -> id in marcadores } }
        }
        ContatoReconhecido(
            contato = contato,
            reconhecimento = reconhecimento,
            conversaId = conversasDoNome.firstOrNull()?.conversationId,
            marcadorId = marcadorId,
            nomeRepetido = repetido,
            doisNumeros = numerosDiferentes(contato) > 1,
            provisorioId = provisorio?.id.takeIf { reconhecimento is Reconhecimento.JaConversou },
        )
    }
}

private fun ContatoCelular.temOTelefone(telefone: String): Boolean {
    val alvo = NumeroContato(telefone, null, 0, null)
    return numeros.any { mesmoTelefone(it, alvo) }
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
    val termo = busca.trim()
    if (termo.isEmpty()) return lista
    val termoNormalizado = normalizeSearchText(termo)
    val porDigitos = digitsOnly(termo).isNotEmpty() && termoNormalizado.none { it.isLetter() }
    return lista.filter { item ->
        normalizeSearchText(item.contato.nome).contains(termoNormalizado) ||
            item.contato.numeros.any { numero ->
                normalizeSearchText(numero.numero).contains(termoNormalizado) ||
                    (porDigitos && phoneMatchesDigitQuery(numero.numero, termo))
            }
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
