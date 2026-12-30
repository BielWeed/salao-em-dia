package com.barberflow.app.conversation

import java.text.Normalizer
import java.util.Locale

/*
 * "Opa", "tudo bem?" e "valeu" são conversa, não nome a procurar. Lista fechada, sem semelhança: cumprimento nunca escolhe, confirma nem
 * cancela. Kotlin puro.
 */

internal enum class Greeting(val answer: String) {
    HELLO("Olá!"),
    PRESENCE("Olá! Estou por aqui."),
    THANKS("De nada!"),
    BYE("Até logo!"),
}

/** [whole] = a mensagem inteira é cumprimento; senão [rest] é o texto sem o cumprimento do começo. */
internal data class GreetingSplit(val greeting: Greeting?, val rest: String) {
    val whole: Greeting? get() = greeting.takeIf { rest.isEmpty() }
}

// Antes das listas: elas já usam estas expressões ao nascer.
private val WORD = Regex("[\\p{L}\\p{N}\\p{M}]+")
private val GREETING_MARKS = Regex("\\p{M}+")
private val REPEATED = Regex("([a-z])\\1+")

private val PHRASES: List<Pair<List<String>, Greeting>> = listOf(
    Greeting.HELLO to "oi|oie|oiee|ola|opa|opaa|eai|eae|eaew|e ai|ei|hey|hello|hi|alo|salve|fala|fala ai|bom dia|boa tarde|boa noite|boa|" +
        "tudo bem|tudo bom|tudo certo|tudo joia|tudo tranquilo|tudo beleza|tudo ok|ta tudo bem|esta tudo bem|td bem|td bom|td certo|tdb|" +
        "como vai|como voce esta|como vc esta|como vc ta|como esta|beleza|blz",
    Greeting.PRESENCE to "ta ai|esta ai|ta por ai|esta por ai|voce ta ai|voce esta ai|vc ta ai|vc esta ai|voces estao ai|vcs estao ai|" +
        "tem alguem ai|alguem ai|tem gente ai",
    Greeting.THANKS to "valeu|vlw|obrigada|obrigado|obg|obgd|obgda|brigada|brigado|brigadao|obrigadao|muito obrigada|muito obrigado|grata|grato",
    Greeting.BYE to "tchau|ate mais|ate logo|ate breve",
).flatMap { (greeting, phrases) -> phrases.split('|').map { squeezedWords(it) to greeting } }.sortedByDescending { it.first.size }

/** Só valem depois de um cumprimento: "oi, amiga", "tudo bem com você?". */
private val COMPANIONS: List<List<String>> = (
    "amiga|amigo|querida|querido|linda|lindo|moca|moco|flor|amor|gente|pessoal|meninas|menina|gata|sumida|sumido|minha linda|minha querida|minha flor|meu amor|" +
        "com voce|com voces|com vc|com vcs|contigo|por ai|ai|e voce|e voces|e vc|e vcs|viu|a todos|a todas|todos|todas"
    ).split('|').map(::squeezedWords).sortedByDescending { it.size }

/** Sem acento, sem maiúscula e sem letra esticada: "Oiii" e "opaaa" são "oi" e "opa". */
private fun squeezed(word: String): String =
    REPEATED.replace(GREETING_MARKS.replace(Normalizer.normalize(word, Normalizer.Form.NFD), "").lowercase(Locale.ROOT), "$1")

private fun squeezedWords(text: String): List<String> = WORD.findAll(text).map { squeezed(it.value) }.toList()

/** Um serviço ou profissional que tem a palavra no nome ("Flor", "Dia de beleza") ganha do cumprimento. */
internal fun splitGreeting(text: String, names: List<String> = emptyList()): GreetingSplit {
    val none = GreetingSplit(null, text)
    if (isClearYes(text)) return none
    val found = WORD.findAll(text).toList()
    val words = found.map { squeezed(it.value) }
    val known = names.map { " ${squeezedWords(it).joinToString(" ")} " }
    fun fits(phrase: List<String>, at: Int): Boolean =
        words.size - at >= phrase.size && phrase.indices.all { words[at + it] == phrase[it] } &&
            known.none { " ${phrase.joinToString(" ")} " in it }
    var at = 0
    var greeting: Greeting? = null
    while (at < words.size) {
        val next = PHRASES.firstOrNull { fits(it.first, at) }
        val companion = if (next == null && greeting != null) COMPANIONS.firstOrNull { fits(it, at) } else null
        // "Oi, tudo bem? Tá aí?" responde ao último assunto, não ao primeiro "oi".
        if (next != null && (greeting == null || next.second != Greeting.HELLO)) greeting = next.second
        at += next?.first?.size ?: companion?.size ?: break
    }
    if (greeting == null) return none
    return GreetingSplit(greeting, if (at == words.size) "" else text.substring(found[at].range.first))
}
