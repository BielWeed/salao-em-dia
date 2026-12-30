package com.barberflow.app.conversation

import java.text.Normalizer
import java.util.Locale

/*
 * Regra do dono (29/12/2026): procurar é flexível, decidir é exato. A exceção é o "sim" da tela que acabou de mostrar UMA
 * coisa para confirmar (a conferência de um agendamento novo ou "você quis dizer?"). Lista fechada, nunca semelhança. Kotlin puro, para os outros apps
 * copiarem igual. No Salão não vale em dia, horário, remarcar nem cancelar.
 */

private const val THUMBS_UP = "\uD83D\uDC4D"

private val CLEAR_YES = setOf(
    "sim", "ok", "confirmar", "confirma", "confirmo", "confirmado", "pode", "pode seguir", "pode confirmar", "isso", "certo",
    "beleza", "fechado",
    // Erros óbvios de "confirmar".
    "confima", "comfirma", "confimar", "comfirmar",
)
private val POLITE = Regex("^por favor | por favor$")
private val MARKS = Regex("\\p{Mn}+")
private val VARIATION_OR_SKIN = Regex("[\\x{1F3FB}-\\x{1F3FF}\\uFE0F]")
private val PUNCTUATION = Regex("[\\s.,;!*]+")

/** A mensagem INTEIRA é um sim claro? "Pode ser", "ok, mas...", "sim, só troca a cerveja" e "sim?" não são. */
internal fun isClearYes(text: String): Boolean {
    val plain = MARKS.replace(Normalizer.normalize(VARIATION_OR_SKIN.replace(text, ""), Normalizer.Form.NFD), "")
        .lowercase(Locale.ROOT)
    val thumbsUp = THUMBS_UP in plain
    val words = PUNCTUATION.replace(plain.replace(THUMBS_UP, " "), " ").trim()
    if (words.isEmpty()) return thumbsUp
    val phrase = POLITE.replace(words, "")
    // "Sim, pode confirmar", "ok, confirmado": duas afirmações da lista também são um sim.
    return phrase in CLEAR_YES || phrase.indices.any { i ->
        phrase[i] == ' ' && phrase.substring(0, i) in CLEAR_YES && phrase.substring(i + 1) in CLEAR_YES
    }
}
