package com.barberflow.app.instalacao

/** Estado visual de um passo nas telas de passo a passo (Bateria e Ligar o robô). */
enum class EstadoPasso { FEITO, ATUAL, FUTURO }

/** Motivo que impede ligar o robô (`paused = false`) neste momento. */
enum class MotivoNaoPodeLigarRobo {
    /** Aparelho com Android anterior ao 9 (API < 28), sem suporte à resposta automática. */
    ANDROID_NAO_SUPORTADO,
    /** Falta aceitar o termo ou liberar o acesso a notificações no passo a passo. */
    FALTA_PASSO_A_PASSO,
    /** Aparelho ainda não foi ativado (licença inativa). */
    FALTA_ATIVACAO,
    /** WhatsApp Business (`com.whatsapp.w4b`) não está instalado neste aparelho. */
    FALTA_WHATSAPP_BUSINESS,
}

/**
 * Mesma regra usada pelo interruptor da Instalação e pelo botão final do guia "Ligar o robô":
 * devolve o motivo que impede gravar `paused = false`, ou `null` quando todos os pré-requisitos estão ok.
 */
fun motivoNaoPodeLigarRobo(
    termoAceito: Boolean,
    notificacoesLiberadas: Boolean,
    licencaAtiva: Boolean,
    whatsappBusinessInstalado: Boolean = true,
    androidSuportado: Boolean = true,
): MotivoNaoPodeLigarRobo? = when {
    !androidSuportado -> MotivoNaoPodeLigarRobo.ANDROID_NAO_SUPORTADO
    !termoAceito || !notificacoesLiberadas -> MotivoNaoPodeLigarRobo.FALTA_PASSO_A_PASSO
    !licencaAtiva -> MotivoNaoPodeLigarRobo.FALTA_ATIVACAO
    !whatsappBusinessInstalado -> MotivoNaoPodeLigarRobo.FALTA_WHATSAPP_BUSINESS
    else -> null
}

/**
 * Verdadeiro quando o robô pode ser ligado (`paused = false`):
 * Android 9+, termo aceito, permissão de notificações liberada, licença ativa e WhatsApp Business instalado.
 */
fun podeLigarRobo(
    termoAceito: Boolean,
    notificacoesLiberadas: Boolean,
    licencaAtiva: Boolean,
    whatsappBusinessInstalado: Boolean = true,
    androidSuportado: Boolean = true,
): Boolean = motivoNaoPodeLigarRobo(
    termoAceito = termoAceito,
    notificacoesLiberadas = notificacoesLiberadas,
    licencaAtiva = licencaAtiva,
    whatsappBusinessInstalado = whatsappBusinessInstalado,
    androidSuportado = androidSuportado,
) == null

/** Estado final do guia após avaliar Android suportado, os 3 passos, a ativação, o WhatsApp Business e a pausa geral (`paused`). */
enum class EstadoFinalRoboGuia {
    /** Aparelho com Android anterior ao 9 (API < 28): o robô não pode responder neste celular. */
    ANDROID_NAO_SUPORTADO,
    /** Ainda falta concluir um dos 3 passos (termo, notificações ou serviço). */
    EM_ANDAMENTO,
    /** Os 3 passos estão feitos; conferindo se o aparelho está ativado. */
    CONFERINDO_ATIVACAO,
    /** Os 3 passos estão feitos, mas falta ativar o aparelho. */
    PRECISA_ATIVACAO,
    /** Os 3 passos e a ativação estão prontos, mas falta instalar o WhatsApp Business. */
    PRECISA_WHATSAPP_BUSINESS,
    /** Os 3 passos, a ativação e o WhatsApp Business estão prontos, mas o robô segue pausado (`paused == true`). */
    PRONTO_PARA_LIGAR,
    /** Os 3 passos, a ativação e o WhatsApp Business estão prontos e o robô está ligado (`paused == false`). */
    RESPONDENDO,
}

/** Estado dos 3 passos do guia "Ligar o robô do WhatsApp", mais pausa geral, ativação, WhatsApp Business e suporte do Android. */
data class EstadoRoboGuia(
    val termo: Boolean,
    val notificacoes: Boolean,
    val servico: Boolean,
    val pausado: Boolean = true,
    val licencaAtiva: Boolean? = true,
    val whatsappBusinessInstalado: Boolean = true,
    val androidSuportado: Boolean = true,
)

/** Resultado derivado para desenhar o progresso, os 3 cartões e a ação final do guia do robô. */
data class ProgressoRoboGuia(
    val passoAtual: Int?,
    val passo1: EstadoPasso,
    val passo2: EstadoPasso,
    val passo3: EstadoPasso,
    val passosConcluidos: Boolean,
    val estadoFinal: EstadoFinalRoboGuia,
) {
    /** Verdadeiro somente quando os 3 passos estão feitos, a licença está ativa e o robô está ligado (`!pausado`). */
    val tudoPronto: Boolean get() = estadoFinal == EstadoFinalRoboGuia.RESPONDENDO
    val estados: List<EstadoPasso> get() = listOf(passo1, passo2, passo3)
}

/**
 * Calcula o passo atual (1, 2, 3 ou `null` quando os 3 passos estão feitos), o estado visual de cada passo
 * e o estado final do guia (considerando ativação do aparelho e pausa geral).
 *
 * Regras:
 * - O passo atual é o primeiro não feito na ordem 1 -> 2 -> 3 (o passo 3 só pode ser atual se o 2 estiver feito).
 * - Se notificações já estiverem liberadas mas o termo não estiver aceito, o passo atual é o 1 e o 2 aparece como FEITO.
 * - O passo 3 só aparece como FEITO quando notificações estão liberadas e o serviço está conectado.
 * - `tudoPronto` só é verdadeiro quando os 3 passos estão feitos, `licencaAtiva == true` e `pausado == false`.
 */
fun calcularProgressoRoboGuia(estado: EstadoRoboGuia): ProgressoRoboGuia {
    if (!estado.androidSuportado) {
        return ProgressoRoboGuia(
            passoAtual = null,
            passo1 = EstadoPasso.FUTURO,
            passo2 = EstadoPasso.FUTURO,
            passo3 = EstadoPasso.FUTURO,
            passosConcluidos = false,
            estadoFinal = EstadoFinalRoboGuia.ANDROID_NAO_SUPORTADO,
        )
    }
    val passoAtual = when {
        !estado.termo -> 1
        !estado.notificacoes -> 2
        !estado.servico -> 3
        else -> null
    }
    val passo1 = if (estado.termo) EstadoPasso.FEITO else EstadoPasso.ATUAL
    val passo2 = when {
        estado.notificacoes -> EstadoPasso.FEITO
        passoAtual == 2 -> EstadoPasso.ATUAL
        else -> EstadoPasso.FUTURO
    }
    val passo3 = when {
        estado.notificacoes && estado.servico -> EstadoPasso.FEITO
        passoAtual == 3 -> EstadoPasso.ATUAL
        else -> EstadoPasso.FUTURO
    }
    val passosConcluidos = passoAtual == null
    val estadoFinal = when {
        !passosConcluidos -> EstadoFinalRoboGuia.EM_ANDAMENTO
        estado.licencaAtiva == null -> EstadoFinalRoboGuia.CONFERINDO_ATIVACAO
        !estado.licencaAtiva -> EstadoFinalRoboGuia.PRECISA_ATIVACAO
        !estado.whatsappBusinessInstalado -> EstadoFinalRoboGuia.PRECISA_WHATSAPP_BUSINESS
        estado.pausado -> EstadoFinalRoboGuia.PRONTO_PARA_LIGAR
        else -> EstadoFinalRoboGuia.RESPONDENDO
    }
    return ProgressoRoboGuia(
        passoAtual = passoAtual,
        passo1 = passo1,
        passo2 = passo2,
        passo3 = passo3,
        passosConcluidos = passosConcluidos,
        estadoFinal = estadoFinal,
    )
}
