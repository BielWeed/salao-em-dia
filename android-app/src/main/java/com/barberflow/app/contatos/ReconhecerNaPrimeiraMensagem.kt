package com.barberflow.app.contatos

import com.barberflow.app.clientesconversas.ehProvisorioDoRobo
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BarberDao
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.messaging.safeTake
import java.util.concurrent.CancellationException

private const val ROTULO_MAX = 120
private const val SEPARADOR_ORIGEM = '\u2063'
private const val PREFIXO_ORIGEM_CONTATOS = "contatos\u2063"

/**
 * Chave de comparação com o mesmo corte em 120 caracteres após limpar marcas invisíveis e espaços
 * (padrão de `ContatosRenomeSync.chaveDe` e `nomeParaOrigem`), garantindo que nomes > 120 chars ou com marcas
 * invisíveis batam entre rótulo do WhatsApp, origem do cliente, marcador e agenda.
 */
private fun chaveDe(nome: String): String = contactNameKey120(nome)
internal const val DEVOLVIDA_EVENT_PREFIX = "devolvida:"
internal const val SEPARADA_EVENT_PREFIX = "separada:"
internal const val SOLTA_EVENT_PREFIX = "solta:"
internal const val VARIOS_EVENT_PREFIX = "varios:"
internal const val MARCADO_EVENT_PREFIX = "marcado:"
internal const val JUNTO_EVENT_PREFIX = "junto:"
internal const val OUTRA_EVENT_PREFIX = "outra:"

/** Onde o reconhecimento lê a agenda do celular. Quem monta o app põe aqui; sem fonte, nunca se liga a cliente. */
internal object FonteDeContatos {
    @Volatile var atual: ContatosFonte? = null
}

/**
 * A conversa que o processador cria quando só a fala do dono chegou (pausada pela dona, sem cliente, nunca processada, sem
 * geração). Quando a pessoa responde, ela já existe e o `observe` não a trata como nova: por isso ela também é reconhecida.
 * Conversa que o dono desbloqueou, separou ou religou tem `automationSince` maior que zero e nunca é esta.
 */
internal fun ehConversaDaDonaSemCliente(b: MessagingBindingEntity): Boolean =
    b.clientId == null && !b.blocked && b.paused && b.pausedAt > 0 && b.automationSince == 0L && b.lastProcessedAt == 0L

/**
 * Marca gravada em `inbound_events` na mesma transação do "Devolver ao robô" para manter o reconhecimento de uma conversa
 * que nasceu só pela fala da dona, amarrada à geração exata ([automationSince]) criada pelo resume. Vai na cópia de
 * segurança (`LocalDataTransfer`, campo `ownerMarks`) para recriar a marca na geração nova ao restaurar.
 */
internal fun devolvidaEventKey(conversationId: String, automationSince: Long): String =
    "$DEVOLVIDA_EVENT_PREFIX$conversationId:$automationSince"

/**
 * Marca gravada em `inbound_events` na mesma transação do "Separar" (`ConversationBindings.separate`) para impedir que uma
 * conversa separada volte a ligar sozinha a um cliente dos contatos se a linha sem cliente for apagada após 7 dias
 * (`pruneUnknownBindings`). Não impede marcador de bloqueio antes de escrever e é apagada quando o dono religa a conversa
 * de propósito (`ConversationBindings.relink`).
 *
 * Vai na cópia de segurança (`LocalDataTransfer`, campo `ownerMarks`) com a hora original, sobrevivendo à restauração;
 * "Apagar todos os dados" continua apagando tudo.
 */
internal fun separadaEventKey(conversationId: String): String =
    "$SEPARADA_EVENT_PREFIX$conversationId"

/**
 * Marca gravada em `inbound_events` na mesma transação do desbloqueio à mão (`ConversationBindings.unblock`) para impedir
 * que um marcador de bloqueio de mesmo nome bloqueie esta conversa de novo ao mudar o rótulo (ou se a linha sem cliente for
 * removida após 7 dias em `pruneUnknownBindings` e recriada), sem gastar o marcador do outro número. É apagada ao bloquear
 * novamente (`ConversationBindings.block`), perde para um marcador pedido depois dela ([marcadoEventKey]) e vai na cópia de segurança (`LocalDataTransfer`, campo `ownerMarks`) com a hora original.
 */
internal fun soltaEventKey(conversationId: String): String =
    "$SOLTA_EVENT_PREFIX$conversationId"

/**
 * Marca gravada em `inbound_events` na mesma transação do marcador de bloqueio quando o contato tem mais de um número ainda
 * sem conversa alcançada: o marcador não é apagado ao virar conversa, continuando válido para os outros números. É apagada
 * junto com o marcador, acompanha a troca de id em `ContatosRenomeSync` e vai na cópia de segurança (`LocalDataTransfer`,
 * campo `ownerMarks`) junto do marcador.
 */
internal fun variosEventKey(marcadorId: String): String =
    "$VARIOS_EVENT_PREFIX$marcadorId"

/**
 * A hora em que o dono pediu o bloqueio que o marcador guarda. Entre ela e a de [soltaEventKey] vence a escolha mais nova:
 * sem a hora, um desbloqueio antigo valeria para sempre contra um bloqueio pedido depois. Marcador de versão antiga não tem.
 * Vai na cópia de segurança (`LocalDataTransfer`, campo `ownerMarks`) com a hora original junto do marcador.
 */
internal fun marcadoEventKey(marcadorId: String): String =
    "$MARCADO_EVENT_PREFIX$marcadorId"

/**
 * Registra que o marcador bloqueou esta conversa, e desbloqueá-la à mão solta os dois: gravada na importação (quando o marcador nasce junto das
 * conversas bloqueadas), onde a agenda prova a pessoa. Nunca quando o marcador bloqueia pelo nome quem escreve. Sem esta marca, o
 * marcador pode ser de um homônimo e fica ao desbloquear a conversa à mão. É apagada com o marcador, acompanha a troca de id
 * em `ContatosRenomeSync` e vai na cópia de segurança junto do marcador.
 */
internal fun juntoEventKey(marcadorId: String, conversationId: String): String =
    "${juntoPrefixo(marcadorId)}$conversationId"

private fun juntoPrefixo(marcadorId: String): String = "$JUNTO_EVENT_PREFIX$marcadorId:"

private suspend fun chavesJunto(dao: BarberDao, marcadorId: String): List<String> =
    juntoPrefixo(marcadorId).let { dao.chavesDeEventos(it, it.dropLast(1) + ";") }

/**
 * A agenda provou que o marcador é de outra pessoa com o mesmo nome, não desta conversa. Guarda a hora do pedido
 * ([marcadoEventKey]) provado: a conversa segue livre desse marcador em toda mensagem seguinte (sem derrubar bloqueios de
 * outros nomes da própria pessoa) e o bloqueio volta a valer se o dono pedir de novo depois. É apagada com o marcador,
 * acompanha a troca de id em `ContatosRenomeSync` e vai na cópia de segurança junto do marcador.
 */
internal fun outraEventKey(marcadorId: String, conversationId: String): String =
    "${outraPrefixo(marcadorId)}$conversationId"

private fun outraPrefixo(marcadorId: String): String = "$OUTRA_EVENT_PREFIX$marcadorId:"

private suspend fun chavesOutra(dao: BarberDao, marcadorId: String): List<String> =
    outraPrefixo(marcadorId).let { dao.chavesDeEventos(it, it.dropLast(1) + ";") }

/** Grava a marca com esta hora mesmo se ela já existir (`insertEvent` sozinho manteria a hora velha). */
internal suspend fun gravarMarcaComHora(dao: BarberDao, eventKey: String, hora: Long) {
    dao.deleteInboundEvent(eventKey)
    dao.insertEvent(InboundEventEntity(eventKey, hora))
}

/**
 * Grava uma escolha do dono (desbloquear à mão, bloquear antes de escrever) com hora sempre maior que a de qualquer outra já
 * guardada. Só a ordem importa: se o relógio do celular estava adiantado e foi acertado, a escolha de agora continua a mais nova.
 */
internal suspend fun gravarEscolhaDoDono(dao: BarberDao, eventKey: String, agora: Long) {
    // ';' vem logo depois de ':' na tabela de caracteres: o intervalo pega todas as chaves com o prefixo.
    val ultima = listOf(SOLTA_EVENT_PREFIX, MARCADO_EVENT_PREFIX, OUTRA_EVENT_PREFIX)
        .mapNotNull { dao.ultimaHoraDeEventos(it, it.dropLast(1) + ";") }
        .maxOrNull()
    gravarMarcaComHora(dao, eventKey, if (ultima == null) agora else maxOf(agora, ultima + 1))
}

/**
 * A agenda provou que cada marcador em [deOutraPessoa] não é desta conversa: guarda a resposta por par (marcador, conversa)
 * com a hora do pedido dele, sem tocar em `solta:` (que vale só para o desbloqueio à mão) nem derrubar bloqueios de outros
 * nomes da própria pessoa. Nunca volta uma prova posterior do mesmo par.
 */
private suspend fun soltarDosPedidos(dao: BarberDao, conversationId: String, deOutraPessoa: List<MessagingBindingEntity>) {
    for (marcador in deOutraPessoa) {
        val pedido = dao.inboundEventAt(marcadoEventKey(marcador.conversationId)) ?: 0L
        val chave = outraEventKey(marcador.conversationId, conversationId)
        gravarMarcaComHora(dao, chave, maxOf(pedido, dao.inboundEventAt(chave) ?: 0L))
    }
}

/** O marcador foi apagado: as marcas dele saem junto. */
internal suspend fun apagarMarcasDoMarcador(dao: BarberDao, marcadorId: String) {
    dao.deleteInboundEvent(variosEventKey(marcadorId))
    dao.deleteInboundEvent(marcadoEventKey(marcadorId))
    chavesJunto(dao, marcadorId).forEach { dao.deleteInboundEvent(it) }
    chavesOutra(dao, marcadorId).forEach { dao.deleteInboundEvent(it) }
}

/** O marcador trocou de id: as marcas por conversa dele (`junto:` e `outra:`) acompanham. */
internal suspend fun levarJunto(dao: BarberDao, de: String, para: String) {
    if (de == para) return
    for (chave in chavesJunto(dao, de)) {
        val nova = juntoEventKey(para, chave.removePrefix(juntoPrefixo(de)))
        dao.inboundEventAt(chave)?.let { dao.insertEvent(InboundEventEntity(nova, it)) }
        dao.deleteInboundEvent(chave)
    }
    for (chave in chavesOutra(dao, de)) {
        val nova = outraEventKey(para, chave.removePrefix(outraPrefixo(de)))
        dao.inboundEventAt(chave)?.let { hora ->
            // Na fusão de dois marcadores, preserva a hora mais nova para acompanhar o `marcado:` sobrevivente.
            gravarMarcaComHora(dao, nova, maxOf(hora, dao.inboundEventAt(nova) ?: hora))
        }
        dao.deleteInboundEvent(chave)
    }
}

/**
 * Os [marcadores] que valem para esta conversa. Ficam de fora os anteriores a um desbloqueio à mão ([soltaEventKey]) e os
 * que a agenda já provou serem de outra pessoa para esta conversa ([outraEventKey]), salvo se o dono pediu esse bloqueio de
 * novo depois. O marcador descartado continua guardado para o outro número (ou para o homônimo) e não pode ser gasto aqui.
 */
private suspend fun marcadoresQueValem(
    dao: BarberDao,
    conversationId: String,
    marcadores: List<MessagingBindingEntity>,
): List<MessagingBindingEntity> {
    val solta = dao.inboundEventAt(soltaEventKey(conversationId))
    return marcadores.filter { marcador ->
        val outra = dao.inboundEventAt(outraEventKey(marcador.conversationId, conversationId))
        if (solta == null && outra == null) return@filter true
        val pedido = dao.inboundEventAt(marcadoEventKey(marcador.conversationId)) ?: 0L
        (solta == null || pedido > solta) && (outra == null || pedido > outra)
    }
}

/**
 * Forma da conversa que a marca `devolvida:` mantém reconhecível (sem cliente, não bloqueada, nunca processada e com
 * geração positiva). Usada por [ehConversaReconhecivel] e pela restauração de cópia (`LocalDataTransfer`).
 */
internal fun ehConversaDevolvidaReconhecivel(b: MessagingBindingEntity): Boolean =
    b.clientId == null && !b.blocked && b.lastProcessedAt == 0L && b.automationSince > 0L

/**
 * Conversa ainda elegível para o reconhecimento na primeira mensagem: a forma atual ([ehConversaDaDonaSemCliente]) OU
 * uma conversa devolvida a partir dela que segue na geração marcada em `inbound_events` (sem cliente, não bloqueada, nunca
 * processada, `automationSince > 0`). Só consulta o banco quando a forma barata já bate.
 */
internal suspend fun ehConversaReconhecivel(db: AppDatabase, b: MessagingBindingEntity): Boolean {
    if (ehConversaDaDonaSemCliente(b)) return true
    if (!ehConversaDevolvidaReconhecivel(b)) return false
    return db.dao().inboundEventCount(devolvidaEventKey(b.conversationId, b.automationSince)) > 0
}

/**
 * O robô reconhece quem o dono já trouxe dos contatos na PRIMEIRA mensagem (ver `ConversationBindings.observe`).
 *
 * Roda para uma conversa que o app ainda não conhece ([atual] nulo) ou para uma conversa ainda reconhecível
 * ([ehConversaReconhecivel]: a que a fala do dono criou sozinha ou a devolvida ao robô a partir dela). O WhatsApp mostra ao
 * robô apenas o NOME (o número nunca chega), e para contato salvo esse nome é o dos contatos do celular. Por isso só
 * reconhece com a chave de nome ([contactNameKey]), nunca com número, e nunca com rótulo que não serve ([isMatchableLabel]:
 * vazio, "Conversa", "~nome", número).
 *
 * Na ordem, a primeira que valer:
 *  1. Há marcador de "bloquear antes de escrever" com a mesma chave de nome: a conversa NASCE bloqueada (mantém o cliente do
 *     marcador) e o marcador é apagado. Bloqueio vem primeiro e vale também para homônimo: é o lado seguro. Quando [atual] já
 *     existe (conversa reconhecível), marcador sem cliente que a [agenda] prova ser de OUTRA pessoa ([marcadoresSemOutraPessoa])
 *     é descartado sem ser gasto e fica gravado em [outraEventKey]; se todos saírem, segue para o passo 2; na dúvida, bloqueia.
 *     A conversa que o dono separou ([separadaEventKey]) nasce bloqueada sem cliente, e o marcador que é de um cliente fica.
 *     Sem dono único, nenhum marcador de cliente existente é apagado por ordem de hash.
 *  2. Há UM cliente trazido dos contatos cujo nome no WhatsApp ou apelido tem a mesma chave, sem conversa nenhuma, a conversa
 *     não foi separada pelo dono ([separadaEventKey]), E a agenda do celular ([agenda], lida ANTES, fora da transação)
 *     confirma: tem um contato com esse nome cujo telefone é o do cliente (ou mais de um contato com esse nome onde todos
 *     têm exatamente um número e ele é o telefone do cliente em todos). Aí a conversa fica ligada a ele (com o robô ligado,
 *     ou com a pausa da dona se foi ela quem escreveu primeiro) e o nome pendente do cliente some (o apelido fica).
 *  3. Nada disso: devolve falso e quem chamou faz o que sempre fez (conversa sem cliente; o robô cadastra o cliente).
 *
 * Sem permissão, leitura que falhou, nenhum contato confirmado ou dois ou mais com o nome que não sejam o mesmo número único:
 * não liga. Foi o que fechou o risco de um estranho com o mesmo nome (outra "Maria") virar o cliente.
 *
 * PRECISA rodar dentro da transação de quem chama: a conversa e a baixa do marcador/nome pendente são um passo só.
 * Devolve verdadeiro quando já gravou a conversa [id] (quem chamou não grava mais nada).
 */
internal suspend fun reconhecerNaPrimeiraMensagem(
    db: AppDatabase,
    id: String,
    label: String,
    now: Long,
    atual: MessagingBindingEntity?,
    agenda: LeituraContatos?,
    jaVerificadaReconhecivel: Boolean = false,
): Boolean {
    if (atual != null && !jaVerificadaReconhecivel && !ehConversaReconhecivel(db, atual)) return false
    val mostrado = safeTake(label, ROTULO_MAX)
    if (!isMatchableLabel(mostrado)) return false
    val chave = chaveDe(label)
    val dao = db.dao()
    val clientes = db.clientesDao()

    val comEsteNome = clientes.contactPreBlocks().filter { chaveDe(it.displayLabel) == chave }
    if (comEsteNome.isNotEmpty()) {
        // Conversa desbloqueada à mão pelo dono (e eventualmente podada após 7 dias): a escolha dele vence o marcador,
        // que fica intacto para o outro número. A menos que o bloqueio tenha sido pedido DEPOIS do desbloqueio.
        val validos = marcadoresQueValem(dao, id, comEsteNome)
        if (validos.isNotEmpty()) {
            val marcadores = if (atual != null) {
                val clienteDaConversa = atual.clientId?.let { dao.client(it) }
                marcadoresSemOutraPessoa(validos, agenda, chave, atual.displayLabel, clienteDaConversa)
            } else {
                validos
            }
            // A agenda provou que esses pedidos são de outra pessoa. O telefone que provou isso some do rótulo agora, então a
            // resposta fica gravada por par: sem ela, a próxima mensagem bloquearia. Bloqueio mais novo desse marcador volta a valer.
            if (marcadores.size < validos.size) {
                val idsValidos = marcadores.mapTo(HashSet()) { it.conversationId }
                soltarDosPedidos(dao, id, validos.filter { it.conversationId !in idsValidos })
            }
            if (marcadores.isNotEmpty()) {
                dao.deleteInboundEvent(soltaEventKey(id))
                // Mais de um marcador com o mesmo nome (homônimos): não dá para saber de quem é; nasce bloqueada SEM cliente, e
                // nenhum marcador de cliente existente é apagado por ordem de hash. Cliente apagado também não vira vínculo.
                // Conversa que o dono separou também nasce bloqueada SEM cliente: ligada ao do marcador, ela voltaria a ser dele no Desbloquear.
                val separada = dao.inboundEventCount(separadaEventKey(id)) > 0
                val dono = marcadores.map { it.clientId }.distinct().singleOrNull()?.takeIf { !separada && dao.client(it) != null }
                // Todos apontam para o mesmo cliente que existe: são o mesmo bloqueio gravado por dois caminhos (contato e cliente), saem juntos.
                // Na separada, o marcador de um cliente fica: a conversa não é a dele, e ele segue bloqueado para quando escrever.
                // Sem dono único (!separada), prefere marcador sem cliente e depois 1 órfão (cliente apagado); quando todos pertencem
                // a clientes existentes distintos, nenhum sai por ordem de conversationId (SHA-256).
                val consumidos: List<MessagingBindingEntity> = when {
                    dono != null -> marcadores
                    separada -> marcadores.filter { it.clientId == null }.take(1)
                    else -> {
                        val semCliente = marcadores.firstOrNull { it.clientId == null }
                        if (semCliente != null) {
                            listOf(semCliente)
                        } else {
                            val clientesExistentes = HashMap<String, Boolean>()
                            var orfao: MessagingBindingEntity? = null
                            for (marcador in marcadores) {
                                val cid = marcador.clientId ?: continue
                                val existe = clientesExistentes[cid]
                                    ?: (dao.client(cid) != null).also { clientesExistentes[cid] = it }
                                if (!existe) {
                                    orfao = marcador
                                    break
                                }
                            }
                            if (orfao != null) listOf(orfao) else emptyList()
                        }
                    }
                }
                for (marcador in consumidos) {
                    // Com vários números o marcador continua, e aqui não se grava [juntoEventKey]: só o nome casou, e quem escreveu pode
                    // ser um homônimo. Desbloqueá-lo não pode soltar a pessoa que o dono bloqueou.
                    if (dao.inboundEventCount(variosEventKey(marcador.conversationId)) == 0) {
                        clientes.deleteMessagingBinding(marcador.conversationId)
                        apagarMarcasDoMarcador(dao, marcador.conversationId)
                    }
                }
                if (atual != null) {
                    // Igual a bloquear a conversa (ConversationBindings.block): nada pendente, nenhuma sessão, nenhum menu.
                    dao.cancelPendingOutbox(id)
                    dao.deleteConversation(id)
                    db.menus().delete(id)
                }
                val bloqueada = atual?.copy(
                    displayLabel = mostrado,
                    clientId = dono,
                    paused = true,
                    blocked = true,
                    invalidStreak = 0,
                    pausedAt = 0L,
                    // Conversa de verdade sempre tem hora (hora zero é o que marca um marcador).
                    lastSeenAt = now.coerceAtLeast(1L),
                ) ?: MessagingBindingEntity(
                    conversationId = id,
                    displayLabel = mostrado,
                    clientId = dono,
                    paused = true,
                    lastSeenAt = now.coerceAtLeast(1L),
                    automationSince = 0,
                    lastProcessedAt = 0,
                    blocked = true,
                    invalidStreak = 0,
                    pausedAt = 0,
                )
                dao.saveMessagingBinding(bloqueada)
                return true
            }
        }
    }

    // A agenda do celular precisa confirmar que há contato único (ou mesma pessoa) com este nome antes de consultar `clients`:
    // desconhecidos novos chegam aqui com `agenda == null` (evitando qualquer leitura de `clients` dentro da transação), e
    // quando a agenda foi lida fora da transação, `candidatoDosContatos` revalida o banco ao vivo dentro dela.
    val lidos = agenda as? LeituraContatos.Lidos ?: return false
    val contatosDaChave = lidos.contatos.filter { chaveDe(it.nome) == chave }
    if (!saoMesmaPessoa(contatosDaChave)) return false
    if (dao.inboundEventCount(separadaEventKey(id)) > 0) return false
    val (cliente, origem) = candidatoDosContatos(db, chave) ?: return false
    if (!contatosDaChave.all { contatoTemOTelefone(it, cliente.phone) }) return false

    // Só o nome pendente some: o apelido e a CHAVE do contato ficam (é por ela que a T14 aprende o nome novo), e o resto do
    // cliente (confirmação do nome, telefone...) não se toca. Montar um Contatos novo aqui perdia a chave.
    dao.saveClient(cliente.copy(source = encodeOrigem(origem.copy(nomeNoWhatsApp = null))))
    val ligada = atual?.copy(displayLabel = mostrado, clientId = cliente.id, lastSeenAt = now)
        ?: MessagingBindingEntity(
            conversationId = id,
            displayLabel = mostrado,
            clientId = cliente.id,
            paused = false,
            lastSeenAt = now,
            automationSince = 0,
            lastProcessedAt = 0,
            blocked = false,
            invalidStreak = 0,
            pausedAt = 0,
        )
    dao.saveMessagingBinding(ligada)
    return true
}

/**
 * Conversa já conhecida e não bloqueada cujo rótulo MUDA de chave ([contactNameKey]) para um nome que serve
 * ([isMatchableLabel]) e que tem marcador de "bloquear antes de escrever" (por exemplo: um número não salvo escreveu,
 * foi salvo e bloqueado, ou o contato foi renomeado e bloqueado antes da próxima mensagem).
 *
 * Aplica o bloqueio na mesma transação do chamador com a mesma limpeza de `ConversationBindings.block` (fila de saída,
 * sessão, menu). A conversa mantém o próprio `clientId`, seja qual for (nunca pega o do marcador). Um marcador sem
 * cliente que a [agenda] (lida fora da transação) prova ser de OUTRA pessoa ([marcadoresSemOutraPessoa]) não bloqueia
 * nem é gasto; na dúvida, vale e bloqueia. Só UM marcador sem cliente
 * válido ou do mesmo cliente da conversa é consumido; marcador de outro cliente fica, e não bloqueia a conversa de um
 * cliente confirmado (a dona bloqueou outro cadastro com o mesmo nome), salvo quando o telefone do cliente do marcador
 * é o mesmo do rótulo antigo (quando é telefone) ou do cliente da conversa com DDD dos dois lados
 * ([mesmoTelefoneSemDuvidaDeDdd]): aí são dois cadastros da mesma pessoa e a conversa bloqueia mantendo o próprio
 * `clientId` e o marcador do outro. Só age na MUDANÇA da chave: com o rótulo igual nada roda, senão desbloquear pela
 * tela seria desfeito na próxima mensagem.
 */
internal suspend fun bloquearAoMudarRotulo(
    db: AppDatabase,
    atual: MessagingBindingEntity,
    novoRotulo: String,
    now: Long,
    agenda: LeituraContatos? = null,
    onPendingConfirmations: (clientId: String?, confirmations: List<OutboxEntity>) -> Unit = { _, _ -> },
): Boolean {
    if (atual.blocked) return false
    val mostrado = safeTake(novoRotulo, ROTULO_MAX)
    if (!isMatchableLabel(mostrado)) return false
    val keyNova = chaveDe(novoRotulo)
    if (keyNova == chaveDe(atual.displayLabel)) return false
    val clientes = db.clientesDao()
    val comEsteNome = clientes.contactPreBlocks().filter { chaveDe(it.displayLabel) == keyNova }
    if (comEsteNome.isEmpty()) return false
    val dao = db.dao()
    // Conversa desbloqueada à mão pelo dono depois deste bloqueio: não bloqueia de novo e não gasta o marcador do outro número.
    val marcadores = marcadoresQueValem(dao, atual.conversationId, comEsteNome)
    if (marcadores.isEmpty()) return false
    val clienteDaConversa = atual.clientId?.let { dao.client(it) }
    val validos = marcadoresSemOutraPessoa(marcadores, agenda, keyNova, atual.displayLabel, clienteDaConversa)
    // A agenda provou que esses pedidos são de outra pessoa e o telefone vai sumir do rótulo; guarda a resposta por par.
    if (validos.size < marcadores.size && agenda is LeituraContatos.Lidos) {
        val idsValidos = validos.mapTo(HashSet()) { it.conversationId }
        soltarDosPedidos(dao, atual.conversationId, marcadores.filter { it.conversationId !in idsValidos })
    }
    if (validos.isEmpty()) return false
    val consumido = validos.firstOrNull { atual.clientId != null && it.clientId == atual.clientId }
        ?: validos.firstOrNull { it.clientId == null }
    if (consumido != null) {
        if (dao.inboundEventCount(variosEventKey(consumido.conversationId)) == 0) {
            clientes.deleteMessagingBinding(consumido.conversationId)
            apagarMarcasDoMarcador(dao, consumido.conversationId)
        }
    } else {
        if (clienteDaConversa != null && !clienteDaConversa.ehProvisorioDoRobo() &&
            !mesmoTelefoneDeOutroMarcador(db, atual.displayLabel, clienteDaConversa, validos)
        ) {
            // Só há marcador de OUTRO cliente e esta conversa já é de um cliente confirmado: são dois cadastros, só o nome é igual.
            return false
        }
    }
    val id = atual.conversationId
    // Lê as confirmações PENDING e o cliente ANTES de cancelar a fila e apagar a sessão, na mesma transação.
    val pendingConfirmations = dao.pendingConfirmations(id)
    val clientId = atual.clientId ?: dao.conversation(id)?.clientId
    dao.deleteInboundEvent(soltaEventKey(id))
    dao.cancelPendingOutbox(id)
    dao.deleteConversation(id)
    db.menus().delete(id)
    dao.saveMessagingBinding(
        atual.copy(
            displayLabel = mostrado,
            paused = true,
            blocked = true,
            invalidStreak = 0,
            pausedAt = 0L,
            // Conversa de verdade sempre tem hora (hora zero é o que marca um marcador).
            lastSeenAt = now.coerceAtLeast(1L),
        ),
    )
    if (pendingConfirmations.isNotEmpty()) {
        onPendingConfirmations(clientId, pendingConfirmations)
    }
    return true
}

/** Telefones conhecidos desta conversa com DDD: o rótulo antigo (quando é telefone) e o telefone do cliente, se houver. */
internal fun telefonesComDddDaConversa(rotuloAntigo: String, clienteDaConversa: ClientEntity? = null): List<NumeroContato> {
    val telefones = ArrayList<NumeroContato>(2)
    val rotuloLimpo = contactDisplayName(rotuloAntigo)
    if (pareceRotuloDeTelefone(rotuloLimpo)) {
        val numeroRotulo = NumeroContato(rotuloLimpo, null, 0, null)
        if (numeroRotulo.temDdd()) telefones += numeroRotulo
    }
    val telefoneCliente = clienteDaConversa?.phone?.let(::contactDisplayName).orEmpty()
    if (telefoneCliente.isNotEmpty()) {
        val numeroCliente = NumeroContato(telefoneCliente, null, 0, null)
        if (numeroCliente.temDdd()) telefones += numeroCliente
    }
    return telefones
}

/**
 * Retira os marcadores sem cliente que a agenda prova serem de outra pessoa: existe um contato com o nome novo e o telefone
 * desta conversa, e o contato do marcador (achado pelo `preBlockId(chave)`) tem só números com DDD, nenhum deles o desta
 * conversa. Só o telefone diferente não basta: o do cadastro pode estar velho ou errado. Em qualquer dúvida o marcador fica.
 */
private fun marcadoresSemOutraPessoa(
    marcadores: List<MessagingBindingEntity>,
    agenda: LeituraContatos?,
    keyNova: String,
    rotuloAntigo: String,
    clienteDaConversa: ClientEntity?,
): List<MessagingBindingEntity> {
    if (marcadores.none { it.clientId == null }) return marcadores
    val lidos = agenda as? LeituraContatos.Lidos ?: return marcadores
    val telefonesDaConversa = telefonesComDddDaConversa(rotuloAntigo, clienteDaConversa)
    fun ehDestaConversa(contato: ContatoCelular) =
        contato.numeros.any { numero -> telefonesDaConversa.any { mesmoTelefoneSemDuvidaDeDdd(numero, it) } }
    if (lidos.contatos.none { chaveDe(it.nome) == keyNova && ehDestaConversa(it) }) return marcadores
    val idsSemCliente = marcadores.filter { it.clientId == null }.mapTo(HashSet()) { it.conversationId }
    val contatoDoMarcador = HashMap<String, ContatoCelular?>(idsSemCliente.size)
    for (contato in lidos.contatos) {
        val hash = preBlockId(contato.chave)
        if (hash !in idsSemCliente) continue
        // Mais de um contato com a mesma chave na agenda: dúvida, não descarta o marcador.
        contatoDoMarcador[hash] = if (hash in contatoDoMarcador) null else contato
    }
    return marcadores.filterNot { marcador ->
        if (marcador.clientId != null) return@filterNot false
        val contato = contatoDoMarcador[marcador.conversationId] ?: return@filterNot false
        contato.numeros.isNotEmpty() &&
            contato.numeros.all { it.temDdd() } &&
            !ehDestaConversa(contato)
    }
}

/**
 * O telefone do cliente de algum [marcadores] é o mesmo do rótulo antigo (quando é telefone) ou do [clienteDaConversa],
 * com DDD dos dois lados ([mesmoTelefoneSemDuvidaDeDdd])? Nesse caso são dois cadastros da mesma pessoa.
 */
private suspend fun mesmoTelefoneDeOutroMarcador(
    db: AppDatabase,
    rotuloAntigo: String,
    clienteDaConversa: ClientEntity,
    marcadores: List<MessagingBindingEntity>,
): Boolean {
    val telefonesDaConversa = telefonesComDddDaConversa(rotuloAntigo, clienteDaConversa)
    if (telefonesDaConversa.isEmpty()) return false
    val dao = db.dao()
    for (marcador in marcadores) {
        val donoMarcador = marcador.clientId?.let { dao.client(it) } ?: continue
        val telefoneMarcador = contactDisplayName(donoMarcador.phone)
        if (telefoneMarcador.isEmpty()) continue
        val numeroMarcador = NumeroContato(telefoneMarcador, null, 0, null)
        if (numeroMarcador.temDdd() && telefonesDaConversa.any { mesmoTelefoneSemDuvidaDeDdd(numeroMarcador, it) }) {
            return true
        }
    }
    return false
}

/**
 * Confere se o `source` de `clients` (no formato `"contatos\u2063nome\u2063apelido\u2063hash"`) casa [chave] em
 * `nomeNoWhatsApp` (`partes[1]`) ou `apelido` (`partes[2]`), reproduzindo exatamente `split('\u2063', limit = 4)`
 * de [decodeOrigem] sem alocar lista intermediária.
 */
private fun sourceMatchesContactKey(source: String, chave: String): Boolean {
    if (!source.startsWith(PREFIXO_ORIGEM_CONTATOS)) return false
    val inicioNome = PREFIXO_ORIGEM_CONTATOS.length
    val sep2 = source.indexOf(SEPARADOR_ORIGEM, startIndex = inicioNome)
    val fimNome = if (sep2 < 0) source.length else sep2
    if (fimNome > inicioNome) {
        val nome = source.substring(inicioNome, fimNome)
        if (nome.isNotBlank() && chaveDe(nome) == chave) return true
    }
    if (sep2 < 0) return false
    val inicioApelido = sep2 + 1
    val sep3 = source.indexOf(SEPARADOR_ORIGEM, startIndex = inicioApelido)
    val fimApelido = if (sep3 < 0) source.length else sep3
    if (fimApelido <= inicioApelido) return false
    val apelido = source.substring(inicioApelido, fimApelido)
    return apelido.isNotBlank() && chaveDe(apelido) == chave
}

/**
 * O único cliente trazido dos contatos cujo nome no WhatsApp ou apelido tem a [chave], desde que ainda não tenha conversa
 * nenhuma (ativa, bloqueada ou marcador de bloqueio: quem já tem não é "primeira mensagem"). Dois clientes com o mesmo nome (ou o
 * nome de um igual ao apelido do outro): nenhum, porque ligar errado mostraria o horário de um ao outro.
 */
private suspend fun candidatoDosContatos(db: AppDatabase, chave: String): Pair<ClientEntity, OrigemCliente.Contatos>? {
    val clientes = db.clientesDao()
    var matchedSource: String? = null
    for (source in clientes.contactSourcesWithNames()) {
        if (!sourceMatchesContactKey(source, chave)) continue
        if (matchedSource != null) return null
        matchedSource = source
    }
    val source = matchedSource ?: return null
    val unico = clientes.clientsBySource(source).singleOrNull() ?: return null
    val origem = decodeOrigem(unico.source) as? OrigemCliente.Contatos ?: return null
    if (listOfNotNull(origem.nomeNoWhatsApp, origem.apelido).none { chaveDe(it) == chave }) return null
    if (clientes.bindingsOfClientAll(unico.id).isNotEmpty()) return null
    return unico to origem
}

/**
 * Um contato da agenda confirma o cliente quando algum dos números dele bate com o telefone do cliente.
 * (Para dois ou mais contatos com o mesmo nome, [saoMesmaPessoa] já garantiu que todos têm exatamente um número e é o mesmo.)
 *
 * Contato RENOMEADO que ainda chega com o nome antigo não é ligado, de propósito: com o nome antigo fora da agenda, nada prova quem
 * escreveu (pode ser um homônimo salvo só no WhatsApp), e ligar errado mostra o horário de um ao outro. Custa um cadastro a mais.
 */
private fun contatoTemOTelefone(contato: ContatoCelular, telefoneCliente: String): Boolean =
    contato.numeros.any { numeroConfirmaCliente(it, telefoneCliente) }

private fun numeroConfirmaCliente(numero: NumeroContato, telefoneCliente: String): Boolean =
    mesmoTelefone(numero, NumeroContato(telefoneCliente, null, 0, null))

/**
 * Lê a agenda do celular para o reconhecimento ou mudança de rótulo, ANTES e FORA da transação do Room (a leitura da
 * agenda pode demorar e ninguém segura o banco esperando). Só lê quando vai servir: há fonte, o rótulo serve, e OU a
 * conversa é nova/reconhecível sem marcador com este nome (há exatamente um cliente dos contatos para confirmar e não foi
 * separada) OU é uma conversa conhecida (inclusive reconhecível) não bloqueada cujo rótulo muda de chave para um nome com
 * marcador sem cliente válido e telefone conhecido com DDD. Nada de contato é anotado em registro nenhum.
 * Devolve nulo quando não leu; leitura que falha ou lança vira [LeituraContatos.Falhou].
 */
internal suspend fun precisaLerAgendaParaReconhecer(db: AppDatabase, id: String, label: String): ContatosFonte? {
    val fonte = FonteDeContatos.atual ?: return null
    val mostrado = safeTake(label, ROTULO_MAX)
    if (!isMatchableLabel(mostrado)) return null
    val atual = db.dao().messagingBinding(id)
    val chave = chaveDe(label)
    if (atual == null || ehConversaReconhecivel(db, atual)) {
        val comEsteNome = db.clientesDao().contactPreBlocks().filter { chaveDe(it.displayLabel) == chave }
        val validos = if (comEsteNome.isEmpty()) emptyList() else marcadoresQueValem(db.dao(), id, comEsteNome)
        if (validos.isNotEmpty()) {
            if (atual == null || !precisaDaAgendaAoMudarRotulo(db, atual, chave, marcadoresValidos = validos)) return null
        } else {
            if (db.dao().inboundEventCount(separadaEventKey(id)) > 0) return null
            candidatoDosContatos(db, chave) ?: return null
        }
    } else if (!precisaDaAgendaAoMudarRotulo(db, atual, chave)) {
        return null
    }
    return fonte
}

internal suspend fun lerFonteContatos(fonte: ContatosFonte): LeituraContatos = try {
    fonte.ler()
} catch (cancelado: CancellationException) {
    throw cancelado
} catch (_: Exception) {
    LeituraContatos.Falhou
}

internal suspend fun lerAgendaParaReconhecer(db: AppDatabase, id: String, label: String): LeituraContatos? {
    val fonte = precisaLerAgendaParaReconhecer(db, id, label) ?: return null
    return lerFonteContatos(fonte)
}

private suspend fun precisaDaAgendaAoMudarRotulo(
    db: AppDatabase,
    atual: MessagingBindingEntity,
    keyNova: String,
    marcadoresValidos: List<MessagingBindingEntity>? = null,
): Boolean {
    if (atual.blocked) return false
    if (keyNova == chaveDe(atual.displayLabel)) return false
    if (atual.clientId == null && telefonesComDddDaConversa(atual.displayLabel, null).isEmpty()) return false
    val dao = db.dao()
    val marcadores = marcadoresValidos ?: run {
        val comEsteNome = db.clientesDao().contactPreBlocks().filter { chaveDe(it.displayLabel) == keyNova }
        if (comEsteNome.none { it.clientId == null }) return false
        marcadoresQueValem(dao, atual.conversationId, comEsteNome)
    }
    if (marcadores.none { it.clientId == null }) return false
    if (atual.clientId != null && marcadores.any { it.clientId == atual.clientId }) return false
    val clienteDaConversa = atual.clientId?.let { dao.client(it) }
    return telefonesComDddDaConversa(atual.displayLabel, clienteDaConversa).isNotEmpty()
}
