package com.barberflow.app.clientesconversas

import java.util.Locale

private val LOCALE_PT_BR: Locale = Locale.forLanguageTag("pt-BR")

/**
 * "Pediu atendimento" volta sozinho depois de 1 hora? NÃO. A espera sem prazo foi decisão do dono em 18/12/2026: o robô só
 * volta quando o dono devolve. A tela mostra essa verdade. A tarefa opcional T-R (só com OK do dono) muda o robô e liga
 * esta chave; é o único lugar que muda no texto.
 */
internal const val PEDIDO_BARBEIRO_VOLTA_SOZINHO = false

/**
 * TODOS os textos fixos da tela Clientes com conversas, copiados do desenho (docs/design/2026-12-clientes-conversas,
 * `fonte/telas.py`). É a fonte única: o Salão em Dia e a Adega Flow trocam só este arquivo ao portar. O que muda com o
 * dado (nome, hora, contagem) é função; o resto é constante. Hora é sempre "HH:mm", já formatada por quem chama.
 */
internal object ClientesTextos {
    const val CANCELAR = "Cancelar"

    // ---- Topo: cabeçalho e robô geral (telas 01 a 01d, 05b)
    fun cadastrados(total: Int): String = when (total) {
        0 -> "NENHUM CADASTRADO"
        1 -> "1 CADASTRADO"
        else -> "$total CADASTRADOS"
    }
    /** O que o leitor de tela fala na chave do robô geral. */
    const val DESCRICAO_CHAVE = "Robô para todos"
    const val ROBO_LIGADO = "Robô ligado"
    fun roboLigadoAtendendo(agora: Int): String = if (agora <= 0) ROBO_LIGADO else "Robô ligado · atendendo $agora agora"
    const val ROBO_DESLIGADO = "Robô desligado para todos"
    const val ROBO_CONFERINDO = "Conferindo…"
    const val BOTAO_RESOLVER = "Resolver"
    const val LINK_DESLIGAR_ROBO = "Desligar o robô"
    const val DESLIGAR_TITULO = "Desligar o robô para todos?"
    const val DESLIGAR_MENSAGEM =
        "Ninguém recebe resposta do robô até você ligar de novo. Para parar só uma pessoa, toque nela na lista."
    const val DESLIGAR_CONFIRMAR = "Desligar"

    // ---- Busca, filtros e atalhos
    const val BUSCA_TODOS = "Buscar por nome ou telefone"
    /** Com letra grande, quando a dica inteira não cabe: uma palavra inteira em vez de "Buscar por nome ou telef…". */
    const val BUSCA_CURTA = "Buscar"
    const val BUSCA_COM_VOCE = "Buscar em Com você"
    const val BUSCA_BLOQUEADOS = "Buscar em Bloqueados"
    const val FILTRO_TODOS = "Todos"
    const val FILTRO_COM_VOCE = "Com você"
    const val FILTRO_BLOQUEADOS = "Bloqueados"

    /** Descrição para leitor de tela: "Com você, 6". Sem número (erro de leitura) é só o nome do filtro. */
    fun filtroDescricao(nome: String, quantos: Int?): String = if (quantos == null) nome else "$nome, $quantos"
    fun resultadosEm(quantos: Int, filtro: String): String =
        if (quantos == 1) "1 resultado em $filtro" else "$quantos resultados em $filtro"
    const val LINK_TRAZER_DOS_CONTATOS = "Trazer dos contatos"
    const val LINK_BLOQUEAR_DOS_CONTATOS = "Bloquear dos contatos"
    const val BOTAO_CADASTRAR_A_MAO = "Cadastrar à mão"
    const val BOTAO_NOVO_CLIENTE = "Novo cliente"
    const val BLOQUEADOS_LEGENDA = "O robô não responde estas pessoas."

    // ---- Pessoas sem cadastro: quem escreveu e não é cliente (30/12/2026: cartão e página próprios, fora da lista de clientes)
    const val SEM_CADASTRO_TITULO = "Pessoas sem cadastro"
    fun escreveramNoWhatsApp(quantos: Int): String =
        if (quantos == 1) "1 escreveu no WhatsApp" else "$quantos escreveram no WhatsApp"
    fun bloquearPessoa(nome: String): String = "$BOTAO_BLOQUEAR $nome"

    /** [quando]: "há 5 min", "ontem", "25 dez", "às 08:40". */
    fun escreveu(quando: String): String = "Escreveu $quando"

    /** Onde a pessoa aparece junto de clientes (Bloqueados) ou sozinha (a ficha dela): ali é preciso dizer. */
    fun semCadastro(texto: String): String = "$texto · sem cadastro"

    // O alto da página: só diz que o robô responde quando ele está mesmo respondendo.
    const val SEM_CADASTRO_RESPONDE =
        "Elas escreveram no WhatsApp e o robô responde normalmente. Se for família ou fornecedor, bloqueie para o robô não responder."
    const val SEM_CADASTRO_RESPONDE_MENOS_COM_VOCE =
        "Elas escreveram no WhatsApp e o robô responde, menos quem está com você. Se for família ou fornecedor, bloqueie para o robô não responder."
    const val SEM_CADASTRO_TODAS_COM_VOCE =
        "Elas escreveram no WhatsApp e estão com você: o robô parou. Se for família ou fornecedor, bloqueie para o robô não responder."
    const val SEM_CADASTRO_DESLIGADO =
        "Elas escreveram no WhatsApp. O robô está desligado e não responde ninguém. Se for família ou fornecedor, bloqueie para ele não responder quando você ligar."
    const val SEM_CADASTRO_PARADO =
        "Elas escreveram no WhatsApp. O robô não está respondendo: veja o motivo no topo de Clientes. Se for família ou fornecedor, bloqueie para ele não responder quando voltar."
    const val SEM_CADASTRO_CONFERINDO =
        "Elas escreveram no WhatsApp. O app ainda está vendo se o robô pode responder. Se for família ou fornecedor, bloqueie para o robô não responder."
    const val SEM_CADASTRO_NAO_CONFERIDO =
        "Elas escreveram no WhatsApp. Se for família ou fornecedor, bloqueie para o robô não responder."
    const val SEM_CADASTRO_VAZIO_TITULO = "Ninguém sem cadastro"
    const val SEM_CADASTRO_VAZIO_TEXTO = "Quem escrever no WhatsApp e ainda não for cliente aparece aqui."

    // ---- Origem e datas da linha do cliente
    const val ORIGEM_MANUAL = "Cadastrado por você"
    const val ORIGEM_ROBO = "Cadastrado pelo robô"
    const val ORIGEM_CONTATOS = "Trazido dos contatos"
    const val AINDA_NAO_VEIO = "Ainda não veio"
    fun ultimaVisita(data: String): String = "Última visita $data"
    fun veio(data: String): String = "Veio $data"

    /** A data solta numa linha própria, dita por extenso: [quando] é "09:06", "Ontem" ou "28 nov". */
    fun ultimaMensagem(quando: String): String = when {
        quando.equals("ontem", ignoreCase = true) -> "Última mensagem ontem"
        ':' in quando -> "Última mensagem às $quando"
        else -> "Última mensagem em $quando"
    }

    // ---- Telas vazias e erro (01e, 02c, 03b, 02d)
    const val VAZIO_TODOS_TITULO = "Nenhum cliente ainda"
    const val VAZIO_TODOS_TEXTO = "Traga os clientes dos contatos do celular. Quem escrever no WhatsApp, o robô cadastra sozinho."
    // Com o cartão "Pessoas sem cadastro" logo acima, dizer que o robô cadastra quem escreve pareceria mentira.
    const val VAZIO_TODOS_TEXTO_COM_SEM_CADASTRO = "Traga os clientes dos contatos do celular ou cadastre à mão."
    const val VAZIO_COM_VOCE_TITULO = "Ninguém esperando você"
    const val VAZIO_COM_VOCE_TEXTO = "O robô está cuidando de todas as conversas."
    // Robô desligado, pausado ou sem um passo feito: "o robô está cuidando" seria mentira.
    const val VAZIO_COM_VOCE_TEXTO_ROBO_PARADO = "Nenhuma conversa pediu você. Com o robô parado, ninguém recebe resposta dele."
    // Sem saber ainda se ele responde (o estado não foi lido): só o que os dados mostram.
    const val VAZIO_COM_VOCE_TEXTO_CONFERINDO = "Nenhuma conversa pediu você."
    const val VAZIO_BLOQUEADOS_TITULO = "Ninguém bloqueado"
    const val VAZIO_BLOQUEADOS_TEXTO =
        "Bloqueie quem não é cliente, como fornecedor ou família. O robô não responde essas pessoas."
    const val ERRO_TITULO = "Não deu para carregar agora"
    const val ERRO_TEXTO = "Nada foi apagado. Seus clientes continuam guardados."
    const val ERRO_TENTAR_DE_NOVO = "Tentar de novo"
    const val ERRO_TENTANDO = "Tentando…"

    // ---- Selos e linhas de estado (lista, telas 01 a 03)
    const val COM_VOCE = "Com você"
    const val PEDIU_BARBEIRO = "Pediu atendimento"
    const val DUAS_CONVERSAS = "2 conversas neste cliente"
    const val VOCE_CORRIGIU = "Você corrigiu a conversa"
    const val VOCE_RESPONDEU = "Você respondeu"
    const val ROBO_NAO_ENTENDEU = "O robô não entendeu"
    const val BLOQUEADO = "Bloqueado"
    fun comVoceVolta(hora: String): String = "Com você · volta $hora"
    fun voltaSozinho(hora: String): String = "Volta sozinho às $hora"
    const val SO_VOLTA_QUANDO_DEVOLVER = "Só volta quando você devolver"
    const val RESOLVA_EM_CORRIGIR = "Resolva em Corrigir"

    /** Segunda linha com o robô desligado para todos (04e). [nome] é o primeiro nome. */
    fun quandoLigarContinuaAte(nome: String, hora: String, quando: String = QUANDO_LIGAR): String = "$quando, $nome continua com você até $hora"
    fun quandoLigarContinuaAteDevolver(nome: String, quando: String = QUANDO_LIGAR): String = "$quando, $nome continua com você até você devolver"
    fun quandoLigarJaVolta(nome: String, quando: String = QUANDO_LIGAR): String = "$quando, $nome já volta ao robô"
    fun quandoLigarPediuBarbeiro(nome: String): String = "$nome pediu atendimento e espera você."
    fun quandoLigarDuasConversas(nome: String, quando: String = QUANDO_LIGAR): String =
        "$quando, $nome não recebe resposta até você resolver as 2 conversas em Corrigir"
    const val QUANDO_LIGAR = "Quando ligar"
    // Falta um passo: ele não foi desligado, então não é "ligar".
    const val QUANDO_VOLTAR = "Quando o robô voltar"
    fun conversaNaoConferida(nome: String): String = "Não deu para conferir a conversa de $nome agora"

    // ---- Detalhe da pessoa (04 a 06c)
    const val SECAO_ROBO = "ROBÔ PARA ESTA PESSOA"
    const val SECAO_WHATSAPP = "NO WHATSAPP"
    const val BOTAO_EDITAR = "Editar"
    const val BOTAO_DEVOLVER = "Devolver ao robô"
    const val BOTAO_BLOQUEAR = "Bloquear"
    const val BOTAO_DESBLOQUEAR = "Desbloquear"
    const val BOTAO_JA_TENHO = "É um cliente que já tenho"

    const val STATUS_COM_VOCE_TITULO = "Com você — robô pausado"
    fun statusComVoceTexto(hora: String): String = "Você respondeu no WhatsApp, então o robô parou. Ele volta sozinho às $hora."
    fun statusComVoceNaoClienteTexto(hora: String): String = "Você respondeu no WhatsApp. O robô volta sozinho às $hora."
    /** Conversa que você ligou ou corrigiu (`pausedAt = 0`): o desenho só mostra o caso "você respondeu", este é o irmão dele. */
    const val STATUS_COM_VOCE_SEM_PRAZO_TEXTO = "Você assumiu esta conversa, então o robô parou. Só volta quando você devolver."

    /** [hora] nula: a pausa do anti-laço não tem hora. */
    fun statusNaoEntendeuTexto(hora: String?): String =
        if (hora == null) {
            "O robô não entendeu as últimas mensagens e parou. Só volta quando você devolver."
        } else {
            "O robô não entendeu as últimas mensagens e parou. Ele volta sozinho às $hora."
        }
    const val STATUS_PEDIU_TITULO = "Pediu atendimento"

    /** [hora] nula: o pedido ainda sem resposta não volta sozinho (D1). Com hora, o dono já respondeu no WhatsApp. */
    fun statusPediuTexto(hora: String?): String =
        if (hora == null) {
            "O robô parou e espera você. Só volta quando você devolver."
        } else {
            "Você respondeu no WhatsApp, então o robô parou. Ele volta sozinho às $hora."
        }
    const val STATUS_RESPONDE_TITULO = "Respondendo"
    const val STATUS_RESPONDE_TEXTO = "O robô responde esta pessoa sozinho."
    const val STATUS_RESPONDE_NOVO_TEXTO = "Na próxima mensagem, o robô pergunta o nome e cadastra."
    const val STATUS_NAO_CONFERIDO_TITULO = "Não deu para conferir agora"
    const val STATUS_NAO_CONFERIDO_TEXTO = "Nada foi apagado. Toque em \"Tentar de novo\" na tela Clientes."
    const val STATUS_AINDA_NAO_TITULO = "Ainda não escreveu"
    const val STATUS_AINDA_NAO_TEXTO = "O robô responde quando ele escrever pela primeira vez."
    const val STATUS_AINDA_NAO_PARADO_TEXTO = "Com o robô parado, ninguém recebe resposta dele."
    const val STATUS_BLOQUEADO_TITULO = "Bloqueado"
    const val STATUS_BLOQUEADO_TEXTO =
        "O robô não responde esta pessoa. Se desbloquear, ele volta a responder na próxima mensagem."
    const val STATUS_BLOQUEADO_PARADO_TEXTO =
        "O robô não responde esta pessoa. Se desbloquear, ele responde quando voltar a funcionar."

    /** Com 2+ conversas bloqueadas, desbloquear traz todas de volta e o robô não responde até o dono corrigir (D2). */
    fun statusBloqueadoTexto(conversas: Int, roboParado: Boolean = false): String =
        if (conversas < 2) {
            if (roboParado) STATUS_BLOQUEADO_PARADO_TEXTO else STATUS_BLOQUEADO_TEXTO
        } else {
            "Se desbloquear, as $conversas conversas voltam e você indica qual é dele em Corrigir; até lá o robô não responde."
        }

    /** Desbloquear quem também tem uma conversa ativa: o robô para nela até o dono corrigir. */
    fun desbloquearTitulo(nome: String): String = "Desbloquear $nome?"
    const val DESBLOQUEAR_AVISO =
        "Esta pessoa tem outra conversa ativa. Ao desbloquear, o robô vai parar de responder até você indicar em Corrigir qual conversa é dele."
    // Falta um passo (ativação, permissão, conexão): ele não foi desligado, mas não responde ninguém.
    const val STATUS_PARADO_TITULO = "O robô não está respondendo"
    const val STATUS_PARADO_TEXTO = "Veja o motivo no topo de Clientes."
    const val STATUS_CONFERINDO_TITULO = "Conferindo o robô…"
    const val STATUS_CONFERINDO_TEXTO = "O app ainda está vendo se ele pode responder."
    const val STATUS_DESLIGADO_TEXTO = "Ligue no topo de Clientes. Enquanto estiver desligado, ninguém recebe resposta."
    const val STATUS_DUAS_TEXTO =
        "Para ninguém ver o horário de outra pessoa, o robô parou nas duas. Toque em Corrigir na conversa que não é dele."

    fun apareceComo(nome: String): String = "Aparece como “$nome”"
    const val CORRIGIR = "Corrigir"
    const val NOME_NO_APP = "Nome no app"
    const val NOME_NO_WHATSAPP = "Nome no WhatsApp"
    const val RECONHECE_PELO_NOME =
        "O robô reconhece pelo nome dos contatos do celular. Mudou o nome de alguém nos contatos? Abra Clientes uma vez para o robô aprender o nome novo."

    /** Bloquear de quem nunca escreveu é por NOME (o robô só vê o nome no WhatsApp): com nome repetido bloquearia os dois. */
    const val DICA_NOME_REPETIDO = "Mude um dos nomes nos contatos para escolher Bloquear"

    /** D9: cliente cadastrado à mão que nunca escreveu não tem Bloquear (o robô não sabe o nome dele no WhatsApp). */
    const val DICA_SEM_CONVERSA = "Quando ele escrever, você pode bloquear aqui"

    // ---- Corrigir conversa (06b)
    const val CORRIGIR_TITULO = "Corrigir conversa"
    fun corrigirIntro(nome: String): String =
        "$nome tem 2 conversas no WhatsApp. Para ninguém ver o horário de outra pessoa, o robô parou nas duas."
    fun corrigirEstaConversa(nomeNoWhatsApp: String): String =
        "ESTA CONVERSA APARECE COMO “${nomeNoWhatsApp.uppercase(LOCALE_PT_BR)}”"
    const val OUTRO_CLIENTE = "É outro cliente"
    const val OUTRO_CLIENTE_SUB = "Escolher o cliente certo"
    const val SEPARAR = "Separar"
    fun separarDe(nome: String): String = "Separar de $nome"
    const val SEPARAR_SUB = "O robô pergunta o nome de novo"

    // ---- É outro cliente / É um cliente que já tenho (a lista para escolher, na mesma folha)
    const val ESCOLHER_CLIENTE_TEXTO = "Escolha qual cliente cadastrado corresponde a esta conversa."
    const val CONFIRMAR = "Confirmar"
    const val VOLTAR = "Voltar"

    // ---- O que as ações dizem no topo da tela (os mesmos textos do painel antigo)
    const val DEVOLVIDA = "Conversa devolvida ao robô."
    const val DEVOLVER_FALHOU = "Não foi possível devolver ao robô. Tente de novo."
    const val DESBLOQUEADA = "Conversa desbloqueada."
    const val DESBLOQUEADA_COM_MARCADOR =
        "Conversa desbloqueada. Ainda há um bloqueio com este nome em Bloqueados. Se for outro número desta pessoa, desbloqueie lá também."
    const val CONVERSA_NAO_ENCONTRADA = "Conversa não encontrada. Feche e confira a lista."
    const val CLIENTE_ATUALIZADO = "Cliente da conversa atualizado."
    const val TROCAR_FALHOU = "Não foi possível trocar o cliente. Tente de novo."
    const val CONVERSA_SEPARADA = "Conversa separada do cliente."
    const val SEPARAR_FALHOU = "Não foi possível separar do cliente. Tente de novo."
    const val CLIENTE_SALVO = "Cliente salvo."
    const val CLIENTE_REMOVIDO = "Cliente removido."

    // ---- Editar e remover cliente (04g a 04i)
    const val EDITAR_TITULO = "Editar cliente"
    const val ADICIONAR_CLIENTE = "Adicionar cliente"
    const val TELEFONE_EXEMPLO = "(34) 99999-9999"
    const val INFORME_NOME = "Informe o nome do cliente."
    const val USAR_ESSE_CLIENTE = "Usar esse cliente"
    const val SALVAR_MESMO_ASSIM = "Salvar mesmo assim"
    const val CAMPO_NOME = "Nome"
    const val CAMPO_TELEFONE = "Telefone"
    const val SEM_TELEFONE = "Sem telefone"
    fun noWhatsAppApareceComo(nome: String): String =
        "No WhatsApp aparece como “$nome”. Mudar o nome aqui não muda isso: o robô continua reconhecendo."
    const val SALVAR_CLIENTE = "Salvar cliente"
    const val REMOVER_CLIENTE = "Remover cliente"
    const val REMOVER_AVISO = "Só dá para remover quem nunca teve horário."
    fun removerTitulo(nome: String): String = "Remover $nome?"
    private const val REMOVER_MENSAGEM =
        "Ele sai de Clientes. Se escrever de novo, volta a aparecer em “Pessoas sem cadastro” e o robô pergunta o nome."

    /** Remover não desbloqueia: com conversa bloqueada, prometer que o robô pergunta o nome seria falso. */
    fun removerMensagem(temBloqueada: Boolean, temAtiva: Boolean): String = when {
        !temBloqueada -> REMOVER_MENSAGEM
        !temAtiva -> "Ele sai de Clientes, mas continua bloqueado: o robô não responde. Para mudar isso, desbloqueie em Bloqueados."
        else -> "Ele sai de Clientes. A conversa bloqueada continua bloqueada. Na que está ativa, o robô volta a perguntar o nome."
    }
    const val REMOVER_CONFIRMAR = "Remover"
    const val REMOVER_RECUSADO_HISTORICO = "Tem horários ou lembretes no histórico. Não dá para remover."

    /** D4: depois de cancelar, a linha do horário continua, então a recusa vale também; o texto não manda cancelar. */
    fun removerRecusadoFuturo(data: String): String = "Tem horário em $data. Não dá para remover."

    // ---- Faixa depois de bloquear (03d)
    fun bloqueadoAviso(nome: String): String = "$nome bloqueado."
    fun bloqueadoSemDesfazerAviso(nome: String): String =
        "$nome bloqueado. Para desbloquear, toque nessa pessoa em Clientes › Bloqueados."
    const val DESFAZER = "Desfazer"

    // ---- Tela Clientes: busca, cartão "Esperando atendimento" e faixa Desfazer
    const val DESCRICAO_BUSCA = "Buscar cliente por nome ou telefone"
    const val LIMPAR_BUSCA = "Limpar busca"
    const val SEM_RESULTADO_TITULO = "Nenhum cliente encontrado"
    const val SEM_RESULTADO_TEXTO = "Tente buscar por outro nome ou número de telefone."
    fun esperandoTitulo(quantos: Int): String = "Esperando atendimento ($quantos)"
    const val ESPERANDO_AJUDA = "Pediram para falar com uma pessoa. O robô não responde a essas pessoas até você devolver."
    const val ESPERANDO_AJUDA_RESPONDIDOS = "Você já respondeu. O robô volta sozinho 1 hora depois da sua última mensagem."
    const val ESPERANDO_AJUDA_MISTO = "Pediram para falar com uma pessoa. O robô só volta sozinho para quem você já respondeu."
    fun esperandoRespondido(hora: String): String = "Você respondeu · volta às $hora"
    fun esperandoAjuda(respondidos: Int, total: Int): String = when {
        respondidos <= 0 -> ESPERANDO_AJUDA
        respondidos >= total -> ESPERANDO_AJUDA_RESPONDIDOS
        else -> ESPERANDO_AJUDA_MISTO
    }
    const val ESPERANDO_JA_NAO = "Essa conversa já não está esperando atendimento."
    const val AGUARDE_COPIA = "Espere a cópia ou o apagamento de dados terminar e tente de novo."
    const val BLOQUEIO_DESFEITO = "Bloqueio desfeito."
    const val DESFAZER_RECUSADO = "Não deu para desfazer: a conversa mudou nesse meio tempo. Se quiser, desbloqueie pela pessoa."
}
