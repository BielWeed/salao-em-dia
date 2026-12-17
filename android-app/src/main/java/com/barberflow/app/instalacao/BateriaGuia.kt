package com.barberflow.app.instalacao

import java.util.Locale

internal const val PREFS_BATERIA = "barber_flow_bateria"
internal const val KEY_PASSO2_FEITO = "passo2_feito"
internal const val KEY_PASSO3_FEITO = "passo3_feito"

/** Grupo de fabricante usado para adaptar o passo 2 do guia de bateria. */
enum class Marca { XIAOMI, SAMSUNG, OUTRA }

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

/** Título e explicação do passo 2 conforme a marca do aparelho. */
fun textosDoPasso2(m: Marca): Pair<String, String> = when (m) {
    Marca.XIAOMI -> "Deixar iniciar sozinho" to "Na tela que abrir, ligue o Salão em Dia."
    Marca.SAMSUNG -> "Tirar da lista de apps em suspensão" to "Em Bateria, deixe o Salão em Dia como Sem restrições."
    Marca.OUTRA -> "Deixar rodar em segundo plano" to "Em Bateria, escolha Sem restrições para o Salão em Dia."
}
