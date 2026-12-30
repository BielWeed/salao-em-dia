package com.barberflow.app.conversation

import java.text.Normalizer
import java.util.Locale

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

    /** Quem combina, na ordem para mostrar. */
    fun ids(): List<String> = when (this) {
        is Found -> listOf(id)
        is Suggest -> listOf(id)
        is Options -> ids
        NotFound, NotASearch -> emptyList()
    }
}

private const val MAX_SEARCH_WORDS = 5

/** Saudação e pergunta: com elas o texto nunca escolhe sozinho, mesmo sem ponto de interrogação ("quanto custa a manicure"). */
private val ASKING_WORDS = setOf(
    "oi", "ola", "bom dia", "boa tarde", "boa noite", "tem", "teria", "faz", "fazem", "voce", "voces", "vc", "vcs", "ai", "posso", "quer",
    "quanto", "custa", "qual", "valor", "preco", "disponivel",
    // "Meu agendamento de manicure" pode ser um horário já marcado.
    "meu", "minha", "meus", "minhas", "agendamento",
)

/** Palavras de apoio, que não dizem o que a cliente procura. */
private val SUPPORT_WORDS = ASKING_WORDS + setOf(
    "quero", "queria", "gostaria", "gostaria de", "preciso", "vou", "pode ser", "fazer", "marcar", "agendar", "agenda",
    "me", "eu", "um", "uma", "por favor", "favor", "pfv", "pf", "servico", "horario",
)
private val PERSON_WORDS = SUPPORT_WORDS + setOf("profissional", "atendente", "dona", "ser", "prefiro")
private val CANCEL_COMMANDS = setOf("cancelar", "cancela", "desmarcar", "desmarca")
/** Só na conferência, onde mudam apenas o texto: nas telas de busca não abrem a lista de agendamentos. */
private val OTHER_CANCEL_WORDS = setOf("cancele", "cancelamento", "desmarque", "desisti", "desisto", "desistir")
private val WHOLE_GIVING_UP = setOf("nao quero mais", "nao quero", "deixa", "esquece")
private val GIVING_UP = listOf(
    "deixa pra la", "deixa para la", "deixa quieto", "nao vou mais", "nao vou poder", "nao vou conseguir", "nao posso mais",
    "nao consigo mais", "nao da mais", "mudei de ideia",
)
private val RESCHEDULE_COMMANDS = setOf("remarcar", "remarca", "reagendar", "reagenda")
private val APPOINTMENT_COMMANDS = CANCEL_COMMANDS + RESCHEDULE_COMMANDS
private val REFUSALS = setOf("nao", "nem", "nunca", "menos", "exceto")
internal val REFUSAL_SIGNS = listOf("\uD83D\uDC4E", "❌", "🚫", "🙅")
private const val EITHER = "ou"
private const val WITHOUT = "sem"

/** Frases inteiras que escolhem "Qualquer disponível"; "qualquer horário" não é uma delas. */
private val ANYONE = setOf("qualquer", "qualquer um", "qualquer uma", "qualquer disponivel", "tanto faz")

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
    Relation("cortar", listOf("corte"), NOT_HAIR),
    Relation("alisar alisamento", listOf("progressiva", "selagem"), NOT_HAIR),
    Relation("pintar tinta", listOf("colorac", "tintur", "luzes", "mecha"), NOT_HAIR),
)

/** [services] = só os que podem ser agendados agora. */
internal fun searchService(text: String, services: List<NamedOption>): NameSearch = search(
    text,
    services,
    SUPPORT_WORDS,
    services.map { NameEntry(it.id, it.name, group = "", extraTexts = relatedWords(it.name)) },
    // "Aparecem todos os que são relacionados": o de nome igual vem primeiro, mas não esconde os outros.
    showRelated = true,
)

/**
 * [people] = só quem faz o serviço escolhido e pode atender. Com [nicknames], o começo do nome ("Rafa") também serve para perguntar.
 * Adriana e Adriano são iguais para a comparação, e "Ana" acha "Ana Paula": só o nome igual segue direto.
 */
internal fun searchProfessional(text: String, people: List<NamedOption>, nicknames: Boolean = true): NameSearch {
    if ('?' !in text && REFUSAL_SIGNS.none { it in text } && writtenWords(text).joinToString(" ") in ANYONE) {
        people.firstOrNull { it.id == ANY_PROFESSIONAL_ID }?.let { return NameSearch.Found(it.id) }
    }
    val plain = splitGreeting(text, people.map { it.name }).rest
    val found = search(text, people, PERSON_WORDS, people.map { NameEntry(it.id, it.name, group = "") }, showRelated = false)
    if (found == NameSearch.Found(ANY_PROFESSIONAL_ID)) return NameSearch.Suggest(ANY_PROFESSIONAL_ID)
    val query = recognizedQuery(plain, PERSON_WORDS)
    if (found != NameSearch.NotFound || !nicknames || ' ' in query || query.length < 2) return found
    return suggestion(people.filter { person -> person.id != ANY_PROFESSIONAL_ID && writtenWords(person.name).any { it.startsWith(query) } }.map { it.id })
}

internal const val ANY_PROFESSIONAL_ID = "qualquer"

/** "Não", "não!": só isso, sem mais nada. */
internal fun isPlainNo(text: String): Boolean = writtenWords(text) == listOf("nao")

/** "Quero cancelar minha escova": vem antes da busca e só abre a lista de agendamentos; nada é cancelado aqui. */
internal fun isAppointmentCommand(text: String): Boolean {
    if (writtenWords(text).any { it in REFUSALS }) return false
    val words = recognizedQuery(text, SUPPORT_WORDS).split(' ')
    return words.size <= MAX_SEARCH_WORDS && words.any { it in APPOINTMENT_COMMANDS }
}

/** Fala em cancelar ou em remarcar, mesmo com "não" junto: só muda o texto da conferência, que nunca decide por escrito. */
internal fun speaksOfCancelling(text: String): Boolean = writtenWords(text).let { words ->
    words.any { it in CANCEL_COMMANDS || it in OTHER_CANCEL_WORDS } || words.joinToString(" ").let { said ->
        said in WHOLE_GIVING_UP || GIVING_UP.any { it in said }
    }
}
internal fun speaksOfRescheduling(text: String): Boolean = writtenWords(text).any { it in RESCHEDULE_COMMANDS }

/** "Opa, quero manicure" procura só "quero manicure", e "opa" sozinho não procura nada. */
private fun search(text: String, options: List<NamedOption>, support: Set<String>, entries: List<NameEntry>, showRelated: Boolean): NameSearch {
    val split = splitGreeting(text, options.map { it.name })
    // Vale para a mensagem inteira: "❌ opa manicure" também recusa.
    val refused = split.greeting != null && ('\n' in text.trim() || REFUSAL_SIGNS.any { it in text })
    if (split.whole != null || refused) return NameSearch.NotASearch
    val found = searchPlain(split.rest, options, support, entries, showRelated)
    return if (split.greeting != null && found is NameSearch.Found) NameSearch.Suggest(found.id) else found
}

private fun searchPlain(text: String, options: List<NamedOption>, support: Set<String>, entries: List<NameEntry>, showRelated: Boolean): NameSearch {
    val query = searchableQuery(text, support) ?: return NameSearch.NotASearch
    val spoken = writtenWords(text)
    val literal = options.any { writtenWords(it.name) == spoken }
    if (REFUSAL_SIGNS.any { it in text } || (!literal && spoken.any { it in REFUSALS })) return NameSearch.NotASearch
    val either = !literal && EITHER in spoken
    val match = findByName(query, entries)
    val words = query.split(" ")
    val ids = if (words.size > 1 && WITHOUT !in words && (either || match == NameMatch.None || match is NameMatch.Maybe)) {
        // "Pé e mão", "manicure ou cabelo": mostra o que serve para cada palavra.
        val each = words.flatMap { strongIds(findByName(it, entries)) }.toSet() + match.ids()
        options.map { it.id }.filter { it in each }
    } else {
        match.ids()
    }
    val same = (match as? NameMatch.Clear)?.id?.takeIf { id -> recognizedQuery(options.first { it.id == id }.name) in setOf(query, recognizedQuery(text)) }
        ?: return suggestion(ids)
    val others = if (showRelated) strongIds(findByName(query, entries.filterNot { it.id == same })) else emptyList()
    // Pergunta ("Bia?", "e a escova"), saudação ("bom dia, Bia") e alternativa nunca escolhem: o robô confirma antes.
    val asking = '?' in text || (!literal && (spoken.first() == "e" || recognizedQuery(text, support - ASKING_WORDS) != query))
    val all = (listOf(same) + others + ids).distinct()
    return if (all.size == 1 && !asking && !either) NameSearch.Found(same) else suggestion(all)
}

private fun suggestion(ids: List<String>): NameSearch = when (ids.size) {
    0 -> NameSearch.NotFound
    1 -> NameSearch.Suggest(ids[0])
    else -> NameSearch.Options(ids)
}

/** O nome procurado, sem acento, maiúscula nem palavra de apoio; nulo quando não há o que procurar. */
private fun searchableQuery(text: String, support: Set<String>): String? {
    if ('\n' in text.trim() || isClearYes(text)) return null
    val query = recognizedQuery(text, support)
    val words = query.split(" ").filter { it.isNotEmpty() }
    // "Quero 2" e "às 2" não são nome: quem decide por número é o número sozinho.
    return query.takeIf { words.size in 1..MAX_SEARCH_WORDS && words.any { word -> word.any(Char::isLetter) } }
}

private val ACCENTS = Regex("\\p{Mn}+")
private val NOT_LETTERS = Regex("[^a-z0-9]+")

/** Todas as palavras escritas, sem acento: [recognizedQuery] tira "ou" e "nem", que mudam o sentido. */
private fun writtenWords(text: String): List<String> =
    Normalizer.normalize(text, Normalizer.Form.NFD).replace(ACCENTS, "").lowercase(Locale.ROOT).split(NOT_LETTERS).filter { it.isNotEmpty() }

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
