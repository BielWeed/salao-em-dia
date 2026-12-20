package com.barberflow.app.instalacao

import java.util.Locale

internal const val PREFS_BATERIA = "barber_flow_bateria"
internal const val KEY_PASSO2_FEITO = "passo2_feito"
internal const val KEY_PASSO3_FEITO = "passo3_feito"
internal const val ERRO_ABRIR_AJUSTE_BATERIA =
    "Não foi possível abrir o ajuste. Abra Configurações › Apps › Salão em Dia."

/** Grupo de fabricante usado para adaptar o passo 2 do guia de bateria. */
enum class Marca { XIAOMI, SAMSUNG, OUTRA }

/** Qual tela o atalho do passo 2 conseguiu abrir (permite adaptar o texto quando cai no plano B). */
enum class TelaAjustePasso2 {
    /** Abriu a tela direta de Início automático na Xiaomi (MIUI/HyperOS). */
    AUTOSTART,
    /** Abriu a lista "Apps que nunca entram em suspensão" na Samsung (Device Care). */
    SAMSUNG_NUNCA_SUSPENDER,
    /** Abriu a tela padrão "Informações do app" do Android. */
    INFORMACOES_APP,
    /** Nenhuma tela pôde ser aberta; o usuário precisa abrir manualmente nas Configurações. */
    NENHUMA,
}

/** Estado interno do passo 2 (ajuste do fabricante): controla volta das Configurações, botão "Já fiz" e orientação. */
data class EstadoPasso2(
    val aguardandoVolta: Boolean = false,
    val podeConfirmar: Boolean = false,
    val telaAberta: TelaAjustePasso2? = null,
    val erro: String? = null,
)

/** Estado dos 3 passos do guia. `bateriaLivre == null` conta como não feito. */
data class EstadoGuia(
    val bateriaLivre: Boolean?,
    val passo2: Boolean,
    val passo3: Boolean,
)

/** Classifica `Build.MANUFACTURER` em Xiaomi (inclui Redmi e POCO), Samsung ou outra marca. */
fun marcaDe(manufacturer: String): Marca {
    val normalized = manufacturer.trim().lowercase(Locale.ROOT)
    return when {
        normalized.contains("xiaomi") || normalized.contains("redmi") || normalized.contains("poco") -> Marca.XIAOMI
        normalized.contains("samsung") -> Marca.SAMSUNG
        else -> Marca.OUTRA
    }
}

/** Nome curto exibido no chip "Seu celular: <Marca>". */
fun nomeDaMarca(manufacturer: String): String {
    val trimmed = manufacturer.trim()
    if (trimmed.isEmpty()) return "Celular"
    return when (marcaDe(trimmed)) {
        Marca.XIAOMI -> "Xiaomi"
        Marca.SAMSUNG -> "Samsung"
        Marca.OUTRA -> {
            val base = if (trimmed == trimmed.uppercase(Locale.ROOT) && trimmed.length > 2) {
                trimmed.lowercase(Locale.ROOT)
            } else {
                trimmed
            }
            base.replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
            }
        }
    }
}

/** Primeiro passo ainda pendente na ordem 1 -> 2 -> 3, ou `null` quando os 3 estão feitos. */
fun passoAtual(e: EstadoGuia): Int? = when {
    e.bateriaLivre != true -> 1
    !e.passo2 -> 2
    !e.passo3 -> 3
    else -> null
}

/** Ordem de telas que o atalho do passo 2 tenta abrir conforme a marca do aparelho. */
fun telasCandidatasPasso2(m: Marca): List<TelaAjustePasso2> = when (m) {
    Marca.XIAOMI -> listOf(TelaAjustePasso2.AUTOSTART, TelaAjustePasso2.INFORMACOES_APP)
    Marca.SAMSUNG -> listOf(TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER, TelaAjustePasso2.INFORMACOES_APP)
    Marca.OUTRA -> listOf(TelaAjustePasso2.INFORMACOES_APP)
}

/** Percorre as telas candidatas da marca e devolve qual abriu de fato (ou [TelaAjustePasso2.NENHUMA]). */
fun escolherTelaPasso2(m: Marca, tentarAbrir: (TelaAjustePasso2) -> Boolean): TelaAjustePasso2 {
    for (tela in telasCandidatasPasso2(m)) {
        if (tentarAbrir(tela)) return tela
    }
    return TelaAjustePasso2.NENHUMA
}

/**
 * Título e explicação do passo 2 conforme a marca do aparelho e a tela efetivamente aberta.
 * Na Xiaomi e na Samsung, se o plano B abrir "Informações do app" (ou se o atalho falhar),
 * adapta o texto em vez de prometer a tela direta do fabricante.
 */
fun textosDoPasso2(m: Marca, telaAberta: TelaAjustePasso2?): Pair<String, String> = when (m) {
    Marca.XIAOMI -> when (telaAberta) {
        TelaAjustePasso2.INFORMACOES_APP, TelaAjustePasso2.NENHUMA ->
            "Deixar iniciar sozinho" to "Ligue Início automático e, em Economia de bateria, escolha Sem restrições para o Salão em Dia."
        null, TelaAjustePasso2.AUTOSTART, TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER ->
            "Deixar iniciar sozinho" to "Ligue o Salão em Dia nesta tela. Depois, em Informações do app > Economia de bateria, escolha Sem restrições."
    }
    Marca.SAMSUNG -> when (telaAberta) {
        TelaAjustePasso2.INFORMACOES_APP, TelaAjustePasso2.NENHUMA ->
            "Tirar da lista de apps em suspensão" to "Em Bateria, deixe o Salão em Dia como Sem restrições."
        null, TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER, TelaAjustePasso2.AUTOSTART ->
            "Tirar da lista de apps em suspensão" to "Adicione o Salão em Dia na lista de apps que nunca entram em suspensão."
    }
    Marca.OUTRA -> "Deixar rodar em segundo plano" to "Em Bateria, escolha Sem restrições para o Salão em Dia."
}

/** Título e explicação padrão do passo 2 conforme a marca do aparelho. */
fun textosDoPasso2(m: Marca): Pair<String, String> = textosDoPasso2(m, telaAberta = null)

/** Atualiza o estado do passo 2 após tentar abrir o ajuste (se falhar, libera "Já fiz" e mantém a orientação manual). */
fun aoTentarAbrirPasso2(atual: EstadoPasso2, resultado: TelaAjustePasso2): EstadoPasso2 = when (resultado) {
    TelaAjustePasso2.AUTOSTART,
    TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER,
    TelaAjustePasso2.INFORMACOES_APP,
    -> EstadoPasso2(
        aguardandoVolta = !atual.podeConfirmar,
        podeConfirmar = atual.podeConfirmar,
        telaAberta = resultado,
        erro = null,
    )
    TelaAjustePasso2.NENHUMA -> EstadoPasso2(
        aguardandoVolta = false,
        podeConfirmar = true,
        telaAberta = TelaAjustePasso2.NENHUMA,
        erro = ERRO_ABRIR_AJUSTE_BATERIA,
    )
}

/**
 * Atualiza o estado do passo 2 no `ON_RESUME`.
 * Se uma tela de ajuste foi aberta, destrava "Já fiz" ao voltar; se a abertura tinha falhado,
 * preserva a orientação manual e o botão "Já fiz".
 */
fun aoVoltarNoPasso2(atual: EstadoPasso2): EstadoPasso2 = if (atual.aguardandoVolta) {
    atual.copy(
        aguardandoVolta = false,
        podeConfirmar = true,
        erro = null,
    )
} else {
    atual
}
