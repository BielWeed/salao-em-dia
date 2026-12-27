package com.barberflow.app.instalacao

/** As 3 telas da configuração inicial, na ordem em que o dono precisa passar por elas. */
enum class EtapaInstalacao { ATIVACAO, ROBO, BATERIA }

/**
 * Devolve as etapas ainda pendentes na ordem ATIVACAO -> ROBO -> BATERIA.
 *
 * `roboPronto` equivale a termo aceito && notificações liberadas && serviço conectado && WhatsApp Business.
 * `bateriaLivre == null` (ainda desconhecida ou sem leitura) conta como pendente.
 * Quando [androidSuportado] é `false` (Android anterior ao 9), a etapa [EtapaInstalacao.ROBO] não entra
 * nas pendentes porque o guia do robô não pode ser concluído nesse aparelho.
 */
fun etapasPendentes(
    licensed: Boolean,
    roboPronto: Boolean,
    bateriaLivre: Boolean?,
    androidSuportado: Boolean = true,
): List<EtapaInstalacao> = buildList(3) {
    if (!licensed) add(EtapaInstalacao.ATIVACAO)
    if (androidSuportado && !roboPronto) add(EtapaInstalacao.ROBO)
    if (bateriaLivre != true) add(EtapaInstalacao.BATERIA)
}

/** Primeira etapa pendente diferente de [atual], ou `null` quando não há próxima. */
fun proximaEtapa(
    pendentes: List<EtapaInstalacao>,
    atual: EtapaInstalacao?,
): EtapaInstalacao? = pendentes.firstOrNull { it != atual }

/**
 * Rótulo do botão principal no topo da Instalação:
 * - nenhuma etapa feita ([pendentes] >= [total]): "Configurar tudo"
 * - falta 1 etapa: "Continuar configuração · falta 1"
 * - faltam 2 ou mais: "Continuar configuração · faltam N"
 * - nenhuma pendente ([pendentes] <= 0): vazio (o botão não deve aparecer)
 */
fun rotuloBotao(pendentes: Int, total: Int = 3): String = when {
    pendentes <= 0 -> ""
    pendentes >= total -> "Configurar tudo"
    pendentes == 1 -> "Continuar configuração · falta 1"
    else -> "Continuar configuração · faltam $pendentes"
}

/** Total de etapas do fluxo "Configurar tudo": 3 no Android 9+, 2 abaixo do 9 (sem o guia do robô). */
fun totalEtapasInstalacao(androidSuportado: Boolean = true): Int =
    if (androidSuportado) 3 else 2

/** Legenda exibida abaixo do botão principal no topo da Instalação. */
fun legendaBotaoInstalacao(androidSuportado: Boolean = true): String =
    if (androidSuportado) {
        "3 passos simples: ativar, ligar o robô e liberar a bateria."
    } else {
        "2 passos simples: ativar e liberar a bateria."
    }

/** Sobrecarga de conveniência de [rotuloBotao] recebendo a lista de etapas pendentes. */
fun rotuloBotao(pendentes: List<EtapaInstalacao>, total: Int = 3): String =
    rotuloBotao(pendentes.size, total)

/** Nome curto usado no botão "Próximo passo: {nome}" ao fim de cada tela. */
fun nomeEtapaInstalacao(etapa: EtapaInstalacao): String = when (etapa) {
    EtapaInstalacao.ATIVACAO -> "ativar o aparelho"
    EtapaInstalacao.ROBO -> "ligar o robô"
    EtapaInstalacao.BATERIA -> "liberar a bateria"
}

/** Rótulo do botão final de cada tela quando ela termina: leva à próxima etapa ou volta à Instalação. */
fun rotuloBotaoFinal(proxima: EtapaInstalacao?): String =
    if (proxima != null) "Próximo passo: ${nomeEtapaInstalacao(proxima)}"
    else "Voltar para a Instalação"
