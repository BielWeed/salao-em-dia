package com.barberflow.app.contatos

/**
 * Os textos fixos das telas dos contatos (permissão 07 a 08b, lista 09 a 09g e resultado 10 e 10b), copiados do desenho
 * (docs/design/2026-12-clientes-conversas, `fonte/telas.py`). Mesma ideia de `ClientesTextos`: fonte única, para o Salão em
 * Dia e a Adega Flow trocarem só este arquivo ao portar. Português simples: quem lê é a dona do salão, não um técnico.
 */
internal object ContatosTextos {
    const val VOLTAR = "Voltar"
    const val CONTINUAR = "Continuar"
    const val AGORA_NAO = "Agora não"

    // ---- 07 e 07b: explicação ANTES de o Android perguntar (o aviso em destaque que a Play exige)
    const val TRAZER_TITULO = "Trazer clientes dos contatos"
    const val TRAZER_SUBTITULO = "Escolha quem vira cliente e quem o robô nunca responde."
    const val BLOQUEAR_TITULO = "Bloquear contatos"
    const val BLOQUEAR_SUBTITULO = "Marque quem o robô nunca deve responder, mesmo antes de escrever."

    const val ESCOLHE_TITULO = "Você escolhe cada pessoa"
    const val ESCOLHE_TEXTO = "Nada entra sozinho."
    const val BLOQUEIE_TITULO = "Bloqueie antes de escreverem"
    const val BLOQUEIE_TEXTO = "Fornecedor, família, amigos."
    const val GUARDADO_TITULO = "Só quem você escolher fica guardado no app"
    const val GUARDADO_TEXTO = "O resto continua só nos contatos do celular."

    /** Diz qual dado é lido e para onde vai (aviso em destaque da Play): logo abaixo dos benefícios, antes do botão. */
    const val DADOS_LIDOS = "O app lê só o nome e o telefone dos seus contatos e não envia nada para fora do celular."

    const val AVISO_ANDROID = "O Android vai perguntar. Toque em Permitir."

    // ---- 08: negou uma vez
    const val NEGOU_TITULO = "Sem acesso aos contatos"
    const val NEGOU_TEXTO =
        "Tudo bem. Para escolher pelos contatos, o Android precisa da sua permissão. Ele ainda deixa perguntar de novo."
    const val NEGOU_ALTERNATIVA = "Prefere não liberar? Dá para cadastrar à mão em Novo cliente."
    const val TENTAR_DE_NOVO = "Tentar de novo"

    // ---- 08b: negou de vez. Os passos são numerados: a dona escolhe e segue por números.
    const val DE_VEZ_TITULO = "Libere nas configurações"
    const val DE_VEZ_INTRO = "O Android não pergunta mais. Faça assim:"
    const val ABRIR_CONFIGURACOES = "Abrir configurações"
    const val PASSO_1 = "Toque em Abrir configurações"
    const val PASSO_2 = "Toque em Permissões"
    const val PASSO_3 = "Toque em Contatos"
    const val PASSO_4 = "Escolha Permitir"
    val PASSOS: List<String> = listOf(PASSO_1, PASSO_2, PASSO_3, PASSO_4)
    /** Só aparece se o celular não tem a tela de configurações do app: o caminho escrito abaixo dos passos. */
    const val ERRO_ABRIR_CONFIGURACOES =
        "Não deu para abrir as configurações. Abra Configurações do celular, toque em Apps, depois em Salão em Dia, Permissões e Contatos."
    const val DE_VEZ_AO_VOLTAR = "Ao voltar para o app, a lista de contatos abre sozinha."

    // ---- 09 a 09g: a lista "Contatos do celular"
    const val LISTA_TITULO = "Contatos do celular"
    fun listaSubtitulo(total: Int): String =
        if (total == 1) "1 contato. Escolha só quem importa." else "$total contatos. Escolha só quem importa."
    const val LISTA_LENDO = "Lendo os contatos do celular…"
    fun listaSubtituloJaConversaram(quantos: Int): String = when (quantos) {
        0 -> "Nenhum contato conversou com você no WhatsApp."
        1 -> "1 já conversou com você no WhatsApp."
        else -> "$quantos já conversaram com você no WhatsApp."
    }
    fun listaSubtituloEscolhidos(quantos: Int): String = when (quantos) {
        0 -> "Nada escolhido ainda."
        1 -> "1 contato escolhido."
        else -> "$quantos contatos escolhidos."
    }
    const val BUSCA_CONTATOS = "Buscar nos contatos"
    const val BUSCA_CURTA = "Buscar"
    const val LIMPAR_BUSCA = "Limpar busca"
    const val FILTRO_TODOS = "Todos"
    const val FILTRO_JA_CONVERSARAM = "Já conversaram"
    const val FILTRO_ESCOLHIDOS = "Escolhidos"
    fun filtroDescricao(nome: String, quantos: Int?): String = if (quantos == null) nome else "$nome, $quantos"

    const val SELETOR_CLIENTE = "Cliente"
    const val SELETOR_BLOQUEAR = "Bloquear"
    const val JA_E_CLIENTE = "Já é cliente"
    const val JA_E_CLIENTE_WHATSAPP = "Já é cliente (pelo WhatsApp)"
    fun jaEClientePeloWhatsApp(nomeCliente: String? = null): String =
        if (nomeCliente.isNullOrBlank()) JA_E_CLIENTE_WHATSAPP else "$JA_E_CLIENTE: $nomeCliente"
    const val JA_BLOQUEADO = "Já está bloqueado"
    const val DOIS_NUMEROS = "2 números"
    fun comEsteNome(quantos: Int): String = "$quantos com este nome"
    fun seletorDescricao(rotulo: String, nome: String, numeroSeRepetido: String?): String =
        if (numeroSeRepetido == null) "$rotulo, $nome" else "$rotulo, $nome, $numeroSeRepetido"

    // Busca sem resultado (09b) e listas vazias
    fun nenhumContatoCom(busca: String): String = "Nenhum contato com “$busca”"
    const val CONFIRA_O_NOME = "Confira o nome ou busque pelo número."
    const val VAZIO_TODOS_TITULO = "Nenhum contato com telefone"
    const val VAZIO_TODOS_TEXTO = "Os contatos sem número não aparecem aqui. Dá para cadastrar à mão em Novo cliente."
    const val VAZIO_JA_CONVERSARAM_TITULO = "Ninguém dos seus contatos conversou ainda"
    const val VAZIO_JA_CONVERSARAM_TEXTO = "Quando um contato escrever para o robô, ele aparece aqui."
    const val VAZIO_ESCOLHIDOS_TITULO = "Nada escolhido ainda"
    const val VAZIO_ESCOLHIDOS_TEXTO = "Toque em Cliente ou Bloquear na linha de cada pessoa."

    // Erro de leitura e passagem do teto
    const val ERRO_LEITURA_TITULO = "Não deu para ler os contatos"
    const val ERRO_LEITURA_TEXTO = "Nada foi guardado nem alterado. Tente de novo."
    const val ERRO_LEITURA_TENTAR = "Tentar de novo"
    const val SEM_ACESSO_TITULO = "Sem acesso aos contatos"
    const val SEM_ACESSO_TEXTO = "O Android não deixou o app ler os contatos. Libere a permissão e abra a lista de novo."
    const val FECHAR = "Fechar"
    fun truncadoTitulo(teto: Int): String = "Só os primeiros $teto contatos"
    const val TRUNCADO_TEXTO = "Quem vem depois, na ordem do alfabeto, não aparece nesta lista. Dá para cadastrar à mão em Novo cliente."

    // Marcar todos os que já conversaram (09c)
    fun marcarOsN(quantos: Int): String = "Marcar os $quantos como cliente"
    fun marcarTitulo(quantos: Int): String = "Marcar os $quantos como cliente?"
    const val MARCAR_TEXTO = "Todos já conversaram com você no WhatsApp. Quem já é cliente fica como está. Dá para desmarcar um por um antes de salvar."
    fun marcarPulados(quantos: Int): String =
        if (quantos == 1) "1 contato com dois números fica de fora: marque esse na linha dele."
        else "$quantos contatos com dois números ficam de fora: marque cada um na linha dele."
    const val CANCELAR = "Cancelar"
    const val MARCAR = "Marcar"

    // Nome repetido (09f)
    fun repetidoTitulo(quantos: Int): String = "$quantos contatos com este nome"
    fun repetidoTexto(nome: String, quantos: Int): String {
        val todos = if (quantos == 2) "os dois" else "os $quantos"
        return "No WhatsApp $todos aparecem como “$nome”, e o robô não sabe qual escreveu. Mude um dos nomes nos contatos para escolher Bloquear."
    }
    const val REPETIDO_CLIENTE_LIBERADO = "Cliente continua liberado: pelo telefone, o app sabe quem é."

    // Salvar e sair (09, 09e)
    const val SALVAR_ESCOLHAS = "Salvar escolhas"
    const val NADA_ESCOLHIDO = "Nada escolhido ainda"
    fun resumoEscolhas(clientes: Int, bloqueados: Int): String {
        val partes = ArrayList<String>(2)
        if (clientes > 0) partes += if (clientes == 1) "1 cliente" else "$clientes clientes"
        if (bloqueados > 0) partes += if (bloqueados == 1) "1 bloqueado" else "$bloqueados bloqueados"
        return if (partes.isEmpty()) NADA_ESCOLHIDO else partes.joinToString(" · ")
    }
    const val SAIR_TITULO = "Sair sem salvar?"
    fun sairTexto(escolhidos: Int): String =
        if (escolhidos == 1) "Você escolheu 1 contato. Se sair agora, ele não é guardado."
        else "Você escolheu $escolhidos contatos. Se sair agora, nenhum é guardado."
    const val CONTINUAR_ESCOLHENDO = "Continuar escolhendo"
    const val SAIR_SEM_SALVAR = "Sair sem salvar"

    // Qual número é o do WhatsApp? (09g)
    const val QUAL_NUMERO_TITULO = "Qual número é o do WhatsApp?"
    fun qualNumeroTexto(nome: String, quantos: Int): String =
        "$nome tem $quantos números nos contatos. O robô precisa saber qual é o do WhatsApp."
    const val USAR_ESTE_NUMERO = "Usar este número"
    /** O nome que o dono deu ao tipo do número, ou o do celular (`Phone.TYPE_*`, só os números: a leitura é de ContatosLeitor). */
    fun tipoDoNumero(tipo: Int, rotulo: String?): String = when (tipo) {
        1 -> "Casa"
        2 -> "Celular"
        3 -> "Trabalho"
        12 -> "Principal"
        17 -> "Celular do trabalho"
        0 -> rotulo?.takeIf { it.isNotBlank() } ?: "Outro"
        else -> "Outro"
    }

    // ---- 10 e 10b: o resultado da importação e o desfazer (textos do desenho)
    const val RESULTADO_TITULO = "Pronto"
    const val DESFEITO_TITULO = "Desfeito"
    const val NADA_GUARDADO = "Nada foi guardado."
    const val VER_CLIENTES = "Ver clientes"
    const val DESFAZER_IMPORTACAO = "Desfazer esta importação"
    const val DESFAZER_TITULO = "Desfazer a importação?"
    const val DESFAZER = "Desfazer"
    const val CONFERINDO_DESFAZER = "Conferindo…"
    const val DESFAZENDO = "Desfazendo…"
    const val SALVAR_FALHOU_TITULO = "Não deu para salvar"
    const val SALVAR_FALHOU_TEXTO = "Nada foi guardado. Suas escolhas continuam marcadas. Tente de novo."
    const val DESFAZER_FALHOU = "Não deu para desfazer. Nada foi alterado. Tente de novo."
    const val RESULTADO_AVISO_RENOMEAR = "Mudou o nome de alguém nos contatos? Abra Clientes uma vez para o robô aprender o nome novo."
    const val RESULTADO_AVISO_DESFAZER = "Dá para desfazer só até você sair desta tela."
    const val CLIENTE_NOVO = "Cliente novo"
    const val AINDA_NAO_ESCREVEU = "Ainda não escreveu"
    const val CONVERSA_LIGADA = "Conversa ligada"
    fun conversaLigadaDeOutro(nomeNoWhatsApp: String): String = "$CONVERSA_LIGADA. No WhatsApp aparece como $nomeNoWhatsApp."
    const val CONVERSA_NAO_LIGADA = "Conversa não ligada. Abra a conversa em Clientes para ligar."
    const val TELEFONE_COMPLETADO = "Telefone completado no cliente"
    fun telefoneCompletado(nomeCliente: String? = null): String =
        if (nomeCliente.isNullOrBlank()) TELEFONE_COMPLETADO else "$TELEFONE_COMPLETADO $nomeCliente"
    const val BLOQUEADO = "Bloqueado"
    const val JA_ESTAVA_BLOQUEADO = "Já estava bloqueado"

    /** Detalhe de uma linha [LinhaImportacao.Bloqueado] na tela de resultado (10). */
    fun bloqueadoDetalhe(jaEstava: Boolean, outrosQueEscreveram: List<String> = emptyList()): String = when {
        jaEstava -> JA_ESTAVA_BLOQUEADO
        outrosQueEscreveram.isEmpty() -> BLOQUEADO
        outrosQueEscreveram.size == 1 ->
            "$BLOQUEADO. O número também está em ${listaDeNomes(outrosQueEscreveram)}, que já escreveu. Se for a mesma pessoa, bloqueie a conversa dela em Clientes."
        else ->
            "$BLOQUEADO. O número também está em ${listaDeNomes(outrosQueEscreveram)}, que já escreveram. Se for a mesma pessoa, bloqueie as conversas dela em Clientes."
    }

    /** Por que o contato ficou de fora: uma frase que diz o que fazer. */
    fun motivoDoPulo(motivo: MotivoPulo, nomeCliente: String? = null): String {
        val cliente = nomeCliente?.takeIf { it.isNotBlank() }
        return when (motivo) {
            MotivoPulo.JA_E_CLIENTE -> if (cliente == null) "Já é cliente." else "Já é cliente: $cliente."
            MotivoPulo.TEM_MARCADOR -> "Já está bloqueado antes de escrever."
            MotivoPulo.CONVERSA_BLOQUEADA -> "Conversa bloqueada. Desbloqueie em Clientes antes de marcar como cliente."
            MotivoPulo.NOME_REPETIDO -> "Nome repetido: bloquear pegaria mais de uma pessoa."
            MotivoPulo.NOME_NAO_SERVE -> "O nome é só um número: o bloqueio não pegaria."
            MotivoPulo.TELEFONE_INVALIDO ->
                if (cliente == null) "O telefone não é aceito no cadastro de cliente."
                else "O telefone não é aceito no cadastro do cliente $cliente."
            MotivoPulo.DOIS_NUMEROS ->
                if (cliente == null) "Tem dois números. Complete o telefone à mão."
                else "Tem dois números. Complete o telefone do cliente $cliente à mão."
            MotivoPulo.MESMO_CLIENTE ->
                if (cliente == null) "Outro contato já completou o telefone deste cliente."
                else "Outro contato já completou o telefone do cliente $cliente."
            MotivoPulo.MUDOU -> "Mudou nos contatos. Abra a lista e escolha de novo."
        }
    }

    /** "2 clientes novos, 1 telefone completado e 2 bloqueados." (singular e plural certos; zero some). */
    fun resumoImportacao(clientes: Int, telefones: Int, bloqueados: Int): String {
        val partes = ArrayList<String>(3)
        if (clientes > 0) partes += if (clientes == 1) "1 cliente novo" else "$clientes clientes novos"
        if (telefones > 0) partes += if (telefones == 1) "1 telefone completado" else "$telefones telefones completados"
        if (bloqueados > 0) partes += if (bloqueados == 1) "1 bloqueado" else "$bloqueados bloqueados"
        return when (partes.size) {
            0 -> NADA_GUARDADO
            1 -> "${partes[0]}."
            else -> partes.dropLast(1).joinToString(", ") + " e " + partes.last() + "."
        }
    }

    fun deixouDeFora(quantos: Int): String = if (quantos == 1) "1 contato ficou de fora." else "$quantos contatos ficaram de fora."

    /** "A", "A e B", "A, B e C"; passando de 4 nomes mostra 4 e "e mais N" (a caixa não vira um muro de nomes). */
    fun listaDeNomes(nomes: List<String>): String {
        if (nomes.size > MAX_NOMES_NO_TEXTO) {
            return nomes.take(MAX_NOMES_NO_TEXTO).joinToString(", ") + " e mais ${nomes.size - MAX_NOMES_NO_TEXTO}"
        }
        return when (nomes.size) {
            0 -> ""
            1 -> nomes[0]
            else -> nomes.dropLast(1).joinToString(", ") + " e " + nomes.last()
        }
    }

    private const val MAX_NOMES_NO_TEXTO = 4

    /** A pergunta 10b: quem sai, quem é desbloqueado e quem fica. */
    fun desfazerTexto(efeito: EfeitoDesfazer): String {
        val saem = efeito.saem
        val desbloqueados = efeito.desbloqueados
        val parciais = efeito.desbloqueadosEmParte
        val deixam = efeito.deixamDeSerCliente
        val deixamComHorario = efeito.deixamDeSerClienteComHorario
        val saindo = saem.size + deixam.size + deixamComHorario.size
        val contagens = ArrayList<String>(3)
        if (saindo > 0) contagens += if (saindo == 1) "Sai 1 cliente" else "Saem $saindo clientes"
        if (desbloqueados.isNotEmpty()) {
            contagens += if (desbloqueados.size == 1) "1 contato é desbloqueado" else "${desbloqueados.size} contatos são desbloqueados"
        }
        if (parciais.isNotEmpty()) {
            contagens += when {
                desbloqueados.isNotEmpty() -> "${parciais.size} em parte"
                parciais.size == 1 -> "1 contato é desbloqueado em parte"
                else -> "${parciais.size} contatos são desbloqueados em parte"
            }
        }
        val frases = ArrayList<String>(8)
        frases += when (contagens.size) {
            0 -> "Ninguém sai nem é desbloqueado."
            1 -> "${contagens[0]}."
            else -> contagens.dropLast(1).joinToString(", ") + " e " + contagens.last() + "."
        }
        if (saem.isNotEmpty()) frases += "${listaDeNomes(saem)} ${if (saem.size == 1) "sai" else "saem"} de Clientes."
        if (deixam.isNotEmpty()) {
            frases += "${listaDeNomes(deixam)} ${if (deixam.size == 1) "deixa" else "deixam"} de ser cliente, mas a conversa continua."
        }
        if (deixamComHorario.isNotEmpty()) {
            frases += "${listaDeNomes(deixamComHorario)} ${if (deixamComHorario.size == 1) "deixa" else "deixam"} de ser cliente, mas a conversa e o horário continuam."
        }
        if (desbloqueados.isNotEmpty()) {
            frases += "${listaDeNomes(desbloqueados)} ${if (desbloqueados.size == 1) "volta" else "voltam"} a receber resposta do robô."
        }
        val continuam = efeito.continuamSemTelefone
        if (continuam.isNotEmpty()) {
            val umSo = continuam.size == 1
            frases += "Quem já tem horário ou conversa fica: ${listaDeNomes(continuam)} ${if (umSo) "continua cliente" else "continuam clientes"} " +
                "e só ${if (umSo) "perde" else "perdem"} o telefone trazido."
        }
        val ficam = efeito.ficamComoEstao
        if (ficam.isNotEmpty()) frases += if (ficam.size == 1) "Fica como está: ${ficam[0]}." else "Ficam como estão: ${listaDeNomes(ficam)}."
        val seguem = efeito.seguemBloqueados
        if (parciais.isNotEmpty()) frases += fraseBloqueioParcial(parciais)
        if (seguem.isNotEmpty()) {
            frases += "${listaDeNomes(seguem)} ${if (seguem.size == 1) "continua bloqueado" else "continuam bloqueados"}."
        }
        if (parciais.isNotEmpty() || seguem.isNotEmpty()) frases += "Desbloqueie em Clientes."
        return frases.joinToString(" ")
    }

    /** O que a tela diz depois de desfazer (no passado, e conta o que não deu para desfazer). */
    fun desfeitoTexto(efeito: EfeitoDesfazer): String {
        val frases = ArrayList<String>(8)
        val saem = efeito.saem
        if (saem.isNotEmpty()) frases += "${listaDeNomes(saem)} ${if (saem.size == 1) "saiu" else "saíram"} de Clientes."
        val deixam = efeito.deixamDeSerCliente
        if (deixam.isNotEmpty()) {
            frases += "${listaDeNomes(deixam)} ${if (deixam.size == 1) "deixou" else "deixaram"} de ser cliente, mas a conversa continua."
        }
        val deixamComHorario = efeito.deixamDeSerClienteComHorario
        if (deixamComHorario.isNotEmpty()) {
            frases += "${listaDeNomes(deixamComHorario)} ${if (deixamComHorario.size == 1) "deixou" else "deixaram"} de ser cliente, mas a conversa e o horário continuam."
        }
        val desbloqueados = efeito.desbloqueados
        if (desbloqueados.isNotEmpty()) {
            frases += "${listaDeNomes(desbloqueados)} ${if (desbloqueados.size == 1) "volta" else "voltam"} a receber resposta do robô."
        }
        val continuam = efeito.continuamSemTelefone
        if (continuam.isNotEmpty()) {
            val umSo = continuam.size == 1
            frases += "${listaDeNomes(continuam)} ${if (umSo) "continua cliente" else "continuam clientes"} " +
                "e só ${if (umSo) "perdeu" else "perderam"} o telefone trazido."
        }
        val ficam = efeito.ficamComoEstao
        if (ficam.isNotEmpty()) frases += "${listaDeNomes(ficam)} ${if (ficam.size == 1) "fica como está" else "ficam como estão"}."
        val parciais = efeito.desbloqueadosEmParte
        val seguem = efeito.seguemBloqueados
        if (parciais.isNotEmpty()) frases += fraseBloqueioParcial(parciais)
        if (seguem.isNotEmpty()) {
            frases += "${listaDeNomes(seguem)} ${if (seguem.size == 1) "continua bloqueado" else "continuam bloqueados"}."
        }
        if (parciais.isNotEmpty() || seguem.isNotEmpty()) frases += "Desbloqueie em Clientes."
        return if (frases.isEmpty()) "Nada para desfazer." else frases.joinToString(" ")
    }

    private fun fraseBloqueioParcial(nomes: List<String>): String = if (nomes.size == 1) {
        "${nomes[0]} volta a receber resposta em um dos números; o outro continua bloqueado."
    } else {
        "${listaDeNomes(nomes)} voltam a receber resposta em um dos números; os outros continuam bloqueados."
    }
}
