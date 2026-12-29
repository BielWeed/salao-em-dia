package com.barberflow.app.contatos

import android.content.Context
import androidx.room.withTransaction
import com.barberflow.app.barbearia.hasCompletePhoneKey
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phonesMatchForComparison
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.MessagingBindingEntity
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Como terminou uma sincronização de nomes. Nenhum caso é erro para a tela: ela só segue em frente. */
internal sealed interface ResultadoRenomeSync {
    /** A permissão de contatos não existe (ou foi tirada): nada foi lido e nada mudou. */
    object SemPermissao : ResultadoRenomeSync

    /** Os contatos não responderam, ou o banco recusou uma gravação (e então NADA foi gravado). */
    object Falhou : ResultadoRenomeSync

    /** [clientesAtualizados]: clientes que aprenderam o nome novo. [marcadoresAtualizados]: bloqueios "antes de escrever" que acompanharam o nome. */
    data class Concluido(val clientesAtualizados: Int, val marcadoresAtualizados: Int) : ResultadoRenomeSync
}

private const val SUFIXO = 8

/**
 * A chave de um nome como ele fica GUARDADO (cortado em 120 como o [encodeOrigem] faz). Nome da agenda com mais de 120
 * caracteres só bate com o que está gravado se os dois lados passarem pelo mesmo corte; senão "renomearia" a cada volta.
 */
private fun chaveDe(nome: String): String = contactNameKey120(nome)

/** O que os contatos lidos sabem dizer, indexado para não comparar cada cliente com os 5000 contatos. */
private class IndiceContatos(contatos: List<ContatoCelular>) {
    private val porNome: Map<String, List<ContatoCelular>> = contatos.groupBy { chaveDe(it.nome) }

    private val porSufixo: Map<String, List<ContatoCelular>> = HashMap<String, MutableList<ContatoCelular>>().also { mapa ->
        for (contato in contatos) for (numero in contato.numeros) for (forma in numero.formasParaComparar()) {
            if (!hasCompletePhoneKey(forma)) continue
            val chave = phoneComparisonKey(forma)
            val lista = mapa.getOrPut(chave.takeLast(SUFIXO)) { ArrayList() }
            if (lista.lastOrNull() !== contato) lista += contato
        }
    }

    /** O hash da chave do contato (o mesmo do marcador de bloqueio e o que vai em `clients.source`) -> o contato, ou nulo se colidir. */
    private val porHash: Map<String, ContatoCelular?> by lazy {
        HashMap<String, ContatoCelular?>().also { mapa ->
            for (contato in contatos) {
                val hash = preBlockId(contato.chave)
                mapa[hash] = if (hash in mapa) null else contato
            }
        }
    }

    fun contatoPorHash(hash: String): ContatoCelular? = porHash[hash]

    fun hashColidiu(hash: String): Boolean = hash in porHash && porHash[hash] == null

    /** Algum contato tem este nome (a chave de [chaveDe])? */
    fun temNome(keyDoNome: String): Boolean = keyDoNome in porNome

    private val repetidoPorNome = HashMap<String, Boolean>()

    /** Mais de uma pessoa com este nome? Contatos com o mesmo número único contam como uma pessoa ([saoMesmaPessoa]). */
    fun nomeRepetido(keyDoNome: String): Boolean = repetidoPorNome.getOrPut(keyDoNome) {
        val grupo = porNome[keyDoNome] ?: return@getOrPut false
        !saoMesmaPessoa(grupo)
    }

    /** Outro contato com número em comum ainda usa [keyDoNome]? Então o marcador não pode largar esse nome. */
    fun outroComMesmoNumeroUsaNome(contato: ContatoCelular, keyDoNome: String): Boolean =
        porNome[keyDoNome].orEmpty().any { outro ->
            outro.chave != contato.chave &&
                contato.numeros.any { n1 -> outro.numeros.any { n2 -> mesmoTelefoneSemDuvidaDeDdd(n1, n2) } }
        }

    /** Os contatos que têm este telefone (identificação completa dos dois lados via [hasCompletePhoneKey]; a comparação é a do app, [phonesMatchForComparison]). */
    fun comTelefone(telefone: String): List<ContatoCelular> {
        if (!hasCompletePhoneKey(telefone)) return emptyList()
        val chave = phoneComparisonKey(telefone)
        return porSufixo[chave.takeLast(SUFIXO)].orEmpty().filter { contato ->
            contato.numeros.any { numero ->
                numero.formasParaComparar().any { forma ->
                    hasCompletePhoneKey(forma) && phonesMatchForComparison(telefone, forma)
                }
            }
        }
    }
}

/**
 * Quem, fora a própria pessoa, já usa um nome no app: o nome, o nome no WhatsApp ou o apelido de outro cliente, e o rótulo
 * de outra conversa (marcadores de bloqueio inclusive). Mesma regra do `nomeRepetido` do detalhe do cliente, mais o nome
 * cadastrado de qualquer cliente (o dono também usa esse nome para achar a pessoa).
 */
private class Catalogo(clientes: List<ClientEntity>, conversas: List<MessagingBindingEntity>) {
    private val donosDoNome: MutableMap<String, MutableSet<String>> = HashMap<String, MutableSet<String>>().also { mapa ->
        for (cliente in clientes) {
            for (chave in chavesDoCliente(cliente.name, decodeOrigem(cliente.source) as? OrigemCliente.Contatos)) {
                mapa.getOrPut(chave) { HashSet() } += cliente.id
            }
        }
    }
    private val conversasPorRotulo: MutableMap<String, MutableMap<String, String?>> =
        HashMap<String, MutableMap<String, String?>>().also { mapa ->
            for (conversa in conversas) {
                mapa.getOrPut(chaveDe(conversa.displayLabel)) { HashMap() }[conversa.conversationId] = conversa.clientId
            }
        }
    private val rotuloPorConversa: MutableMap<String, String> =
        HashMap<String, String>(conversas.size).also { mapa ->
            for (conversa in conversas) {
                mapa[conversa.conversationId] = chaveDe(conversa.displayLabel)
            }
        }

    /** [clientId]: a própria pessoa (nunca conta contra si). [conversationId]: o próprio marcador. */
    fun usadoPorOutro(chaveDoNome: String, clientId: String?, conversationId: String?): Boolean {
        if (donosDoNome[chaveDoNome].orEmpty().any { it != clientId }) return true
        return conversasPorRotulo[chaveDoNome].orEmpty().any { (idConversa, donoConversa) ->
            idConversa != conversationId && (clientId == null || donoConversa != clientId)
        }
    }

    /** Atualiza o índice de conversas quando `gravarMarcador` altera, move ou funde um marcador. */
    fun atualizarMarcador(
        idAntigo: String,
        rotuloAntigo: String,
        novoId: String,
        rotuloNovo: String,
        clientIdFinal: String?,
    ) {
        removerConversa(idAntigo, chaveDe(rotuloAntigo))
        if (novoId != idAntigo) {
            // Na fusão com um marcador existente, remove também o rótulo anterior do destino para não deixar entrada fantasma.
            rotuloPorConversa.remove(novoId)?.let { chaveExistente -> removerDaChave(novoId, chaveExistente) }
        }
        val chaveNova = chaveDe(rotuloNovo)
        conversasPorRotulo.getOrPut(chaveNova) { HashMap() }[novoId] = clientIdFinal
        rotuloPorConversa[novoId] = chaveNova
    }

    private fun removerConversa(conversationId: String, chaveFallback: String) {
        val chaveIndexada = rotuloPorConversa.remove(conversationId)
        if (chaveIndexada != null) {
            removerDaChave(conversationId, chaveIndexada)
        }
        if (chaveIndexada != chaveFallback) {
            removerDaChave(conversationId, chaveFallback)
        }
    }

    private fun removerDaChave(conversationId: String, chaveRotulo: String) {
        val bucket = conversasPorRotulo[chaveRotulo] ?: return
        bucket.remove(conversationId)
        if (bucket.isEmpty()) conversasPorRotulo.remove(chaveRotulo)
    }

    /** Atualiza os nomes indexados de [clientId] quando [aprenderClientes] grava uma nova origem em `clients.source`. */
    fun atualizarCliente(
        clientId: String,
        nomeCadastro: String,
        origemAnterior: OrigemCliente.Contatos,
        origemNova: OrigemCliente.Contatos,
    ) {
        val chavesAntes = chavesDoCliente(nomeCadastro, origemAnterior)
        val chavesDepois = chavesDoCliente(nomeCadastro, origemNova)
        for (removida in chavesAntes) {
            if (removida !in chavesDepois) {
                val donos = donosDoNome[removida] ?: continue
                donos.remove(clientId)
                if (donos.isEmpty()) donosDoNome.remove(removida)
            }
        }
        for (adicionada in chavesDepois) {
            if (adicionada !in chavesAntes) {
                donosDoNome.getOrPut(adicionada) { HashSet() } += clientId
            }
        }
    }

    private fun chavesDoCliente(nomeCadastro: String, origem: OrigemCliente.Contatos?): Set<String> =
        listOfNotNull(nomeCadastro, origem?.nomeNoWhatsApp, origem?.apelido).mapTo(HashSet()) { chaveDe(it) }
}

/**
 * Aprende o nome novo de quem foi renomeado nos contatos do celular. SÓ LEITURA nos contatos (e nunca pede permissão);
 * escreve só em `clients.source` e nos marcadores de "bloquear antes de escrever". Nunca muda o nome, o telefone, a conversa
 * ou a sessão de ninguém, e não anota nada em registro (nome e telefone são do cliente).
 *
 * - Cliente trazido dos contatos COM nome pendente: achado SÓ pela chave do contato (o hash dela em `clients.source`,
 *   [OrigemCliente.Contatos.chaveHash]; use [origemTrazidaDoContato] ao criar o cliente). O nome mudou: o nome novo vira o
 *   pendente e o antigo vira apelido. Cliente sem chave (formato antigo), que já escreveu (nome pendente já limpo, ou conversa
 *   de verdade) ou cujo contato sumiu nunca é tocado. Telefone NUNCA acha cliente: apagar a Mãe e sobrar o Pai com o mesmo
 *   fixo faria um estranho virar o cliente.
 * - Marcador de bloqueio: acha o contato pela chave (a identidade do marcador ou, quando ligado a cliente trazido dos
 *   contatos, a chave gravada no cliente) ou, só quando o cliente não tem chave gravada, pelo telefone do cliente; troca
 *   o rótulo (e a identidade, se a chave que a gerou mudou). Continua bloqueado.
 *
 * Dúvida nunca renomeia: telefone sem DDD, dois contatos com o mesmo telefone (salvo a mesma pessoa, [saoMesmaPessoa]), o nome antigo ainda nos contatos (outra
 * pessoa com o mesmo telefone), lista cortada em 5000 (o contato antigo pode estar no pedaço não lido; só vale o caminho
 * pela chave e pelo telefone não), nome novo que não serve para reconhecer ninguém, e nome novo que já é de outro (outro
 * contato, nome, nome no WhatsApp ou apelido de outro cliente, rótulo de outra conversa): o cliente não o aprende e o
 * marcador NÃO o acompanha, fica com o rótulo antigo (acompanhar bloquearia o outro e liberaria quem o dono bloqueou).
 *
 * Tudo numa transação: lê de novo o banco lá dentro (o robô pode ter gravado desde a leitura dos contatos), e se uma gravação
 * falhar nada fica pela metade. Repetir é seguro: depois da primeira vez o nome pendente já é o novo e nada mais muda.
 */
internal class ContatosRenomeSync(
    private val db: AppDatabase,
    private val fonte: ContatosFonte,
    private val temPermissao: () -> Boolean = { true },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val dao get() = db.dao()
    private val clientes get() = db.clientesDao()

    suspend fun sincronizar(): ResultadoRenomeSync = withContext(io) {
        if (!temPermissao()) return@withContext ResultadoRenomeSync.SemPermissao
        val manutencoesAntes = ManutencoesTerminadas.contar()
        if (DataMaintenanceLock.isMaintenanceActive) return@withContext ResultadoRenomeSync.Falhou
        try {
            // Nada a aprender (nenhum cliente com nome pendente e chave, nenhum bloqueio antes de escrever): nem lê os contatos.
            if (!haOQueAprender()) return@withContext ResultadoRenomeSync.Concluido(0, 0)
            val lidos = when (val leitura = fonte.ler()) {
                is LeituraContatos.Lidos -> leitura
                LeituraContatos.SemPermissao -> return@withContext ResultadoRenomeSync.SemPermissao
                LeituraContatos.Falhou -> return@withContext ResultadoRenomeSync.Falhou
            }
            if (ManutencoesTerminadas.contar() != manutencoesAntes) return@withContext ResultadoRenomeSync.Falhou
            val indice = IndiceContatos(lidos.contatos)
            // Mesma exclusão da importação: não grava durante manutenção nem com decisão pré-restauração em banco trocado.
            val resultado = DataMaintenanceLock.withProcessingIfIdle {
                check(ManutencoesTerminadas.contar() == manutencoesAntes) { "os dados foram trocados durante a sincronização" }
                db.withTransaction {
                    check(ManutencoesTerminadas.contar() == manutencoesAntes) { "os dados foram trocados durante a sincronização" }
                    val todosClientes = clientes.allClients().toMutableList()
                    val todasConversas = clientes.allMessagingBindings()
                    val (atualizados, catalogo) = aprenderClientes(indice, todosClientes, todasConversas)
                    ResultadoRenomeSync.Concluido(
                        atualizados,
                        aprenderMarcadores(
                            indice = indice,
                            listaCortada = lidos.truncado,
                            todosClientes = todosClientes,
                            todasConversas = todasConversas,
                            catalogoInicial = catalogo,
                        ),
                    )
                }
            }
            resultado ?: ResultadoRenomeSync.Falhou
        } catch (cancelado: CancellationException) {
            throw cancelado
        } catch (_: RuntimeException) {
            ResultadoRenomeSync.Falhou
        }
    }

    /** Só vale ler os contatos se há um cliente com nome pendente e chave, ou um bloqueio antes de escrever. */
    private suspend fun haOQueAprender(): Boolean =
        clientes.contactPreBlocks().isNotEmpty() ||
            clientes.contactSourcesWithNames().any { source ->
                val origem = decodeOrigem(source) as? OrigemCliente.Contatos
                origem?.nomeNoWhatsApp != null && origem.chaveHash != null
            }

    private suspend fun aprenderClientes(
        indice: IndiceContatos,
        todosClientes: MutableList<ClientEntity>,
        todasConversas: List<MessagingBindingEntity>,
    ): Pair<Int, Catalogo?> {
        val candidatos = todosClientes
            .mapNotNull { cliente ->
                val origem = decodeOrigem(cliente.source) as? OrigemCliente.Contatos
                if (origem?.nomeNoWhatsApp != null && origem.chaveHash != null) cliente to origem else null
            }
            .sortedWith(compareBy<Pair<ClientEntity, OrigemCliente.Contatos>>({ it.first.name }, { it.first.id }))
        if (candidatos.isEmpty()) return Pair(0, null)
        var atualizados = 0
        val catalogo = Catalogo(todosClientes, todasConversas)
        val conversasPorCliente = todasConversas.groupBy { it.clientId }
        val indicePorId = HashMap<String, Int>(todosClientes.size).also { mapa ->
            todosClientes.forEachIndexed { index, cliente -> mapa[cliente.id] = index }
        }
        for ((cliente, origem) in candidatos) {
            val nomeAntigo = requireNotNull(origem.nomeNoWhatsApp)
            // A chave do contato é a identidade: contato apagado, ou com a chave trocada, não é achado e nada acontece.
            val contato = indice.contatoPorHash(requireNotNull(origem.chaveHash)) ?: continue
            if (!isMatchableLabel(contato.nome)) continue
            val nomeNovo = nomeParaOrigem(contactDisplayName(contato.nome)) ?: continue
            val chaveNova = chaveDe(nomeNovo)
            if (chaveNova == chaveDe(nomeAntigo)) continue
            if (indice.nomeRepetido(chaveNova) || catalogo.usadoPorOutro(chaveNova, cliente.id, null)) continue
            // Quem já tem conversa de verdade já foi reconhecido (o robô limpa o nome pendente nessa hora): não se mexe.
            if (conversasPorCliente[cliente.id].orEmpty().any { !isContactPreBlock(it) }) continue
            val novaOrigem = origem.copy(nomeNoWhatsApp = nomeNovo, apelido = nomeAntigo)
            val novaCodificada = encodeOrigem(novaOrigem)
            if (clientes.updateClientSource(cliente.id, novaCodificada) == 1) {
                indicePorId[cliente.id]?.let { idx -> todosClientes[idx] = cliente.copy(source = novaCodificada) }
                catalogo.atualizarCliente(cliente.id, cliente.name, origem, novaOrigem)
                atualizados++
            }
        }
        return Pair(atualizados, catalogo)
    }

    private suspend fun aprenderMarcadores(
        indice: IndiceContatos,
        listaCortada: Boolean,
        todosClientes: List<ClientEntity>,
        todasConversas: List<MessagingBindingEntity>,
        catalogoInicial: Catalogo?,
    ): Int {
        var atualizados = 0
        val marcadores = todasConversas.filter(::isContactPreBlock).sortedBy { it.conversationId }
        if (marcadores.isEmpty()) return 0
        val catalogo = catalogoInicial ?: Catalogo(todosClientes, todasConversas)
        val clientesPorId = todosClientes.associateBy { it.id }
        for (marcador in marcadores) {
            val marcadorAtual = dao.messagingBinding(marcador.conversationId)?.takeIf(::isContactPreBlock) ?: continue
            val chaveDoRotulo = chaveDe(marcadorAtual.displayLabel)
            val porChave = indice.contatoPorHash(marcadorAtual.conversationId)
            val contato: ContatoCelular
            var novoId = marcadorAtual.conversationId
            if (porChave != null) {
                // A identidade do marcador é o hash da chave deste contato: é ele, com o nome que tiver agora.
                contato = porChave
                if (!isMatchableLabel(contato.nome)) continue
                val nomeNovo = nomeParaOrigem(contactDisplayName(contato.nome)) ?: continue
                val chaveNova = chaveDe(nomeNovo)
                if (chaveNova == chaveDoRotulo) continue
                if (indice.outroComMesmoNumeroUsaNome(contato, chaveDoRotulo)) continue
                if (nomeJaEDeOutro(indice, catalogo, chaveNova, marcadorAtual)) continue
            } else {
                if (indice.hashColidiu(marcadorAtual.conversationId)) continue
                val clientId = marcadorAtual.clientId ?: continue
                val cliente = clientesPorId[clientId] ?: continue
                val chaveOrigem = (decodeOrigem(cliente.source) as? OrigemCliente.Contatos)?.chaveHash
                val achadoPorChave: Boolean
                if (chaveOrigem != null) {
                    // Cliente trazido dos contatos já tem identidade própria na agenda: nunca cai no telefone
                    // (mover o telefone de A para B jamais pode fazer o bloqueio de A passar a bloquear B).
                    if (indice.hashColidiu(chaveOrigem)) continue
                    contato = indice.contatoPorHash(chaveOrigem) ?: continue
                    achadoPorChave = true
                } else {
                    if (listaCortada || cliente.phone.isBlank()) continue
                    val encontrados = indice.comTelefone(cliente.phone)
                    contato = encontrados.singleOrNull()
                        ?: encontrados.takeIf { it.size > 1 && it.map { c -> chaveDe(c.nome) }.distinct().size == 1 && saoMesmaPessoa(it) }?.first()
                        ?: continue
                    achadoPorChave = false
                }
                if (!isMatchableLabel(contato.nome)) continue
                val nomeNovo = nomeParaOrigem(contactDisplayName(contato.nome)) ?: continue
                val chaveNova = chaveDe(nomeNovo)
                val mesmoNome = chaveNova == chaveDoRotulo
                if (!mesmoNome) {
                    if (achadoPorChave) {
                        if (indice.outroComMesmoNumeroUsaNome(contato, chaveDoRotulo)) continue
                    } else {
                        // Outra pessoa com o mesmo telefone (a Mãe continua nos contatos e o Pai tem o fixo de casa) não é renomeio.
                        if (indice.temNome(chaveDoRotulo)) continue
                    }
                    if (nomeJaEDeOutro(indice, catalogo, chaveNova, marcadorAtual)) continue
                }
                if (!rotuloCombinaComOCliente(cliente, chaveDoRotulo)) continue
                val semente = preBlockId(contato.chave)
                val identidadeAtual = marcadorAtual.conversationId == semente || marcadorAtual.conversationId == preBlockId("cliente:$clientId")
                if (!identidadeAtual && !indice.hashColidiu(semente)) novoId = semente
                if (mesmoNome && novoId == marcadorAtual.conversationId) continue
            }
            val rotulo = if (chaveDe(contato.nome) == chaveDoRotulo) marcadorAtual.displayLabel else nomeParaOrigem(contactDisplayName(contato.nome)) ?: continue
            val gravacao = gravarMarcador(marcadorAtual, novoId, rotulo) ?: continue
            catalogo.atualizarMarcador(
                idAntigo = marcadorAtual.conversationId,
                rotuloAntigo = marcadorAtual.displayLabel,
                novoId = gravacao.idFinal,
                rotuloNovo = rotulo,
                clientIdFinal = gravacao.clientIdFinal,
            )
            atualizados++
        }
        return atualizados
    }

    /**
     * O nome novo já é de outro: outro contato da agenda, ou outro cliente / outra conversa do app. O marcador não o acompanha:
     * o robô o acharia pelo nome e bloquearia o outro, e a pessoa que o dono bloqueou ficaria liberada.
     */
    private fun nomeJaEDeOutro(indice: IndiceContatos, catalogo: Catalogo, chaveNova: String, marcador: MessagingBindingEntity): Boolean =
        indice.nomeRepetido(chaveNova) || catalogo.usadoPorOutro(chaveNova, marcador.clientId, marcador.conversationId)

    /**
     * O cliente trazido dos contatos guarda o nome que o robô conhece (e o apelido): o rótulo do marcador tem de ser um deles.
     * Cliente sem nome guardado (cadastrado à mão, ou que já escreveu) não tem com que comparar: vale o telefone.
     */
    private fun rotuloCombinaComOCliente(cliente: ClientEntity, chaveDoRotulo: String): Boolean {
        val origem = decodeOrigem(cliente.source) as? OrigemCliente.Contatos ?: return true
        val conhecidos = listOfNotNull(origem.nomeNoWhatsApp, origem.apelido).map { chaveDe(it) }
        return conhecidos.isEmpty() || chaveDoRotulo in conhecidos
    }

    private data class GravacaoMarcador(val idFinal: String, val clientIdFinal: String?)

    /** Grava o rótulo novo, e a identidade nova se mudou (apaga a linha velha na mesma transação). Nulo: nada mudou. */
    private suspend fun gravarMarcador(marcador: MessagingBindingEntity, novoId: String, rotulo: String): GravacaoMarcador? {
        if (novoId == marcador.conversationId) {
            dao.saveMessagingBinding(marcador.copy(displayLabel = rotulo))
            return GravacaoMarcador(idFinal = marcador.conversationId, clientIdFinal = marcador.clientId)
        }
        val existente = dao.messagingBinding(novoId)
        return when {
            existente == null -> {
                clientes.deleteMessagingBinding(marcador.conversationId)
                dao.saveMessagingBinding(marcador.copy(conversationId = novoId, displayLabel = rotulo))
                levarMarcas(marcador.conversationId, novoId)
                GravacaoMarcador(idFinal = novoId, clientIdFinal = marcador.clientId)
            }
            // Só funde marcadores da mesma pessoa e com o mesmo rótulo (antes ou depois do renome).
            isContactPreBlock(existente) && podeFundirMarcador(marcador, existente, rotulo) -> {
                val clientIdFinal = existente.clientId ?: marcador.clientId
                clientes.deleteMessagingBinding(marcador.conversationId)
                dao.saveMessagingBinding(existente.copy(displayLabel = rotulo, clientId = clientIdFinal))
                levarMarcas(marcador.conversationId, novoId)
                GravacaoMarcador(idFinal = novoId, clientIdFinal = clientIdFinal)
            }
            // A identidade nova é de uma conversa de verdade ou de outro marcador: nunca se mexe nela. O marcador só acompanha o nome.
            chaveDe(marcador.displayLabel) == chaveDe(rotulo) -> null
            else -> {
                dao.saveMessagingBinding(marcador.copy(displayLabel = rotulo))
                GravacaoMarcador(idFinal = marcador.conversationId, clientIdFinal = marcador.clientId)
            }
        }
    }

    private fun podeFundirMarcador(
        marcador: MessagingBindingEntity,
        existente: MessagingBindingEntity,
        rotulo: String,
    ): Boolean {
        val mesmoCliente = existente.clientId == null || marcador.clientId == null || existente.clientId == marcador.clientId
        val chaveExistente = chaveDe(existente.displayLabel)
        // Aceita também o rótulo antigo do próprio marcador quando o destino ainda não aprendeu o novo nome (ex.: fusão antes do renome).
        val mesmoRotulo = chaveExistente == chaveDe(rotulo) || chaveExistente == chaveDe(marcador.displayLabel)
        return mesmoCliente && mesmoRotulo
    }

    /** As marcas do marcador acompanham a troca de id; se o destino já tinha a dele, fica a hora mais nova. */
    private suspend fun levarMarcas(de: String, para: String) {
        for (marca in listOf(::variosEventKey, ::marcadoEventKey)) {
            val hora = dao.inboundEventAt(marca(de)) ?: continue
            dao.deleteInboundEvent(marca(de))
            gravarMarcaComHora(dao, marca(para), maxOf(hora, dao.inboundEventAt(marca(para)) ?: hora))
        }
        levarJunto(dao, de, para)
    }
}

/**
 * A entrada para a tela Clientes: [SincronizarNomesAoEntrar] a chama uma vez a cada volta à tela, e sair da tela cancela a
 * corrida sem deixar nada pela metade.
 *
 * Só roda se a permissão de contatos JÁ existe (senão não lê nada, não pede nada e devolve [ResultadoRenomeSync.SemPermissao]).
 * Tudo em [io]: a leitura dos contatos e as gravações. Nunca lança erro por falha de leitura ou de banco (devolve
 * [ResultadoRenomeSync.Falhou]); só a ordem de cancelar passa. O resultado é para quem quiser atualizar a tela, e pode ser ignorado.
 */
internal suspend fun sincronizarNomesDosContatos(
    context: Context,
    db: AppDatabase,
    io: CoroutineDispatcher = Dispatchers.IO,
    // A agenda do celular: só o teste troca (nulo = a de verdade).
    fonte: ContatosFonte? = null,
): ResultadoRenomeSync {
    val app = context.applicationContext
    return ContatosRenomeSync(db, fonte ?: AndroidContatosFonte(app.contentResolver, io), { temPermissaoDeContatos(app) }, io).sincronizar()
}
