package com.barberflow.app.conversation

/*
 * O que fazer quando a cliente escreve um serviço ou o nome de quem atende, em vez do número. Kotlin puro: recebe só o que pode
 * ser oferecido naquela tela e não lê o banco. Só as listas de serviço e de profissional usam isto; dia, horário, conferência,
 * remarcar e cancelar continuam exatos.
 */

internal data class NamedOption(val id: String, val name: String)

internal sealed interface NameSearch {
    /** Escreveu o nome inteiro e nada mais combina: vale como o número. */
    data class Found(val id: String) : NameSearch

    /** Um só parecido ou relacionado: pergunte "Você quis dizer ...?". */
    data class Suggest(val id: String) : NameSearch

    /** Mais de um: mostre só estes. */
    data class Options(val ids: List<String>) : NameSearch

    data object NotFound : NameSearch

    /** Não é nome a procurar (número, texto longo, só palavras de apoio): segue a resposta de sempre. */
    data object NotASearch : NameSearch
}

private const val MAX_SEARCH_WORDS = 5

/** Palavras de apoio, que não dizem o que a cliente procura. */
private val SUPPORT_WORDS = setOf(
    "quero", "queria", "gostaria", "gostaria de", "preciso", "vou", "posso", "pode ser", "fazer", "faz", "fazem", "marcar", "agendar",
    "agenda", "tem", "teria", "me", "eu", "um", "uma", "meu", "minha", "meus", "minhas", "por favor", "favor", "pfv", "pf", "oi", "ola",
    "bom dia", "boa tarde", "boa noite", "voce", "voces", "vc", "vcs", "ai", "servico", "horario",
)
private val PERSON_WORDS = SUPPORT_WORDS + setOf("profissional", "atendente", "dona", "ser", "prefiro")

/** [asks] traz os serviços com palavra começada por [stems], menos os que têm palavra começada por [except]. */
private class Relation(val asks: String, val stems: List<String>, val except: List<String> = emptyList())

private val NOT_HAIR = listOf("facial", "face", "rosto", "pele", "labial", "corporal", "corpo", "unha", "pe", "mao", "sobrancelha", "cilio", "axila", "virilha", "perna")
private val NOT_NAILS = listOf("capilar", "cabelo", "cilio")

/** Lista pequena e fixa, de um lado só: "unha" lembra manicure, mas "manicure" não traz pedicure. */
private val RELATIONS = listOf(
    Relation("unha", listOf("manicur", "pedicur", "esmalt", "alongament"), NOT_NAILS),
    Relation("mao", listOf("manicur", "esmalt"), NOT_NAILS),
    Relation("pe", listOf("pedicur", "esmalt"), NOT_NAILS),
    Relation("pintar", listOf("manicur", "pedicur", "esmalt"), NOT_NAILS),
    Relation(
        "cabelo",
        listOf("corte", "escova", "colorac", "tintur", "hidratac", "progressiva", "selagem", "luzes", "mecha", "penteado", "capilar"),
        NOT_HAIR,
    ),
    Relation("alisar alisamento", listOf("progressiva", "selagem"), NOT_HAIR),
    Relation("pintar tinta", listOf("colorac", "tintur", "luzes", "mecha"), NOT_HAIR),
)

/** [services] = só os que podem ser agendados agora. */
internal fun searchService(text: String, services: List<NamedOption>): NameSearch {
    val query = searchableQuery(text, SUPPORT_WORDS) ?: return NameSearch.NotASearch
    val entries = services.map { NameEntry(it.id, it.name, group = "", extraTexts = relatedWords(it.name)) }
    val match = findByName(query, entries)
    if (match is NameMatch.Clear && query == plainName(services.first { it.id == match.id }.name, SUPPORT_WORDS)) {
        // "Aparecem todos os que são relacionados": o de nome igual vem primeiro, mas não esconde os outros.
        val others = strongIds(findByName(query, entries.filterNot { it.id == match.id }))
        return if (others.isEmpty()) NameSearch.Found(match.id) else NameSearch.Options(listOf(match.id) + others)
    }
    val words = query.split(" ")
    val ids = if ((match == NameMatch.None || match is NameMatch.Maybe) && words.size > 1 && "sem" !in words) {
        // "Pé e mão", "manicure e cabelo": ninguém tem as duas; mostra o que serve para cada palavra.
        val each = words.flatMap { strongIds(findByName(it, entries)) }.toSet() + match.ids()
        services.map { it.id }.filter { it in each }
    } else {
        match.ids()
    }
    return suggestion(ids)
}

/** [people] = só quem faz o serviço escolhido e pode atender. */
internal fun searchProfessional(text: String, people: List<NamedOption>): NameSearch {
    val query = searchableQuery(text, PERSON_WORDS) ?: return NameSearch.NotASearch
    val match = findByName(query, people.map { NameEntry(it.id, it.name, group = "") })
    // Adriana e Adriano são iguais para a comparação, e "Ana" acha "Ana Paula": só o nome igual segue direto.
    if (match is NameMatch.Clear && query == plainName(people.first { it.id == match.id }.name, PERSON_WORDS)) {
        return NameSearch.Found(match.id)
    }
    return suggestion(match.ids())
}

private fun suggestion(ids: List<String>): NameSearch = when (ids.size) {
    0 -> NameSearch.NotFound
    1 -> NameSearch.Suggest(ids[0])
    else -> NameSearch.Options(ids)
}

/** O nome procurado, sem acento, maiúscula nem palavra de apoio; nulo quando não há o que procurar. */
private fun searchableQuery(text: String, support: Set<String>): String? {
    if ('\n' in text.trim()) return null
    val query = recognizedQuery(text, support)
    val words = query.split(" ").filter { it.isNotEmpty() }
    // "Quero 2" e "às 2" não são nome: quem decide por número é o número sozinho.
    return query.takeIf { words.size in 1..MAX_SEARCH_WORDS && words.any { word -> word.any(Char::isLetter) } }
}

private fun plainName(name: String, support: Set<String>): String = recognizedQuery(name, support)

private fun relatedWords(name: String): List<String> {
    val words = recognizedQuery(name).split(" ")
    // Palavra curta só vale inteira: "pe" não é "pele" nem "penteado".
    fun has(stems: List<String>) = words.any { word -> stems.any { if (it.length <= 3) word == it || word == it + "s" else word.startsWith(it) } }
    return RELATIONS.filter { has(it.stems) && !has(it.except) }.map { it.asks }
}

private fun NameMatch.ids(): List<String> = when (this) {
    is NameMatch.Clear -> listOf(id)
    is NameMatch.Several -> ids
    is NameMatch.Maybe -> ids
    is NameMatch.Type -> ids
    is NameMatch.Related -> ids
    NameMatch.None -> emptyList()
}

private fun strongIds(match: NameMatch): List<String> = if (match is NameMatch.Maybe) emptyList() else match.ids()
