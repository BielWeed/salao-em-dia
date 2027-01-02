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
private val MOVE_COMMANDS = RESCHEDULE_COMMANDS + setOf("remarque", "reagende", "adiar", "adia", "adie")
private val APPOINTMENT_COMMANDS = CANCEL_COMMANDS + MOVE_COMMANDS

/** Sozinhos não dizem nada ("trocar a escova por corte", "mudar meu nome"): ver [asksToMoveBooking]. */
private val CHANGE_VERBS = setOf("mudar", "muda", "mude", "trocar", "troca", "troque", "alterar", "altera", "altere")
private val PASS_VERBS = setOf("passar", "passa", "passe")
private val MINE = setOf("meu", "minha", "meus", "minhas")
private val BOOKING_WORDS = setOf("horario", "horarios", "hora", "agendamento", "agendamentos", "marcacao", "reserva", "data", "dia")
private val WHEN_WORDS = BOOKING_WORDS + setOf(
    "hoje", "amanha", "depois", "segunda", "terca", "quarta", "quinta", "sexta", "sabado", "domingo", "manha", "tarde", "noite", "cedo", "semana", "mes",
)
private val TO = setOf("para", "pra", "pro", "pras", "pros")
private val INSTEAD_OF = setOf("por", "pelo", "pela", "pelos", "pelas")
private val SMALL_WORDS = setOf("o", "a", "os", "as", "ao", "um", "uma", "de", "do", "da", "outro", "outra", "proximo", "proxima", "mais", "essa", "esse", "esta", "este")
/** O que pode vir entre o verbo e a coisa: "muda pra mim por favor a minha escova". */
private val BEFORE_SUBJECT = SMALL_WORDS + MINE + TO + setOf("mim", "por", "favor", "so", "somente", "apenas", "ai", "nosso", "nossa", "aquele", "aquela")
private val SERVICE_ENDS = setOf("de", "do", "da", "com", "no", "na", "as")
private val HOUR_UNITS = setOf("h", "hr", "hrs", "hora", "horas")
/** "Mudar a cor do meu cabelo": quer outro resultado, mesmo quando diz o dia. */
private val NEW_LOOK = setOf("cor", "cores", "tom", "visual", "look", "estilo", "formato")
/**
 * "Mudar meu cabelo", "trocar meu esmalte", "trocar minha manicure": outro visual ou outra pessoa. Só falam de um horário marcado
 * quando dizem para quando: "mudar minha unha pra sexta".
 */
private val LOOK_OR_PERSON = setOf(
    "cabelo", "cabelos", "unha", "unhas", "esmalte", "esmaltes", "sobrancelha", "sobrancelhas", "cilio", "cilios", "mao", "maos", "pe", "pes",
    "manicure", "manicura", "pedicure", "maquiagem", "make",
)
private val CLAUSE_END = Regex("[;!?\\n]|[.,](?!\\d)|\\bmas\\b", RegexOption.IGNORE_CASE)
/** "Não quero mais mudar": a recusa fica a até três palavras antes do verbo, ou fecha a frase ("mudar não"). O resto é o motivo: "mudar porque não vou poder ir". */
private const val REFUSAL_REACH = 3
private val REFUSALS = setOf("nao", "nem", "nunca", "menos", "exceto")
/** "Não vou poder ir, preciso remarcar": este "não" é o motivo, desde que ela também peça a mudança com todas as letras. */
private val CANNOT_COME = setOf("vou", "vai", "posso", "poderei", "consigo", "conseguirei", "da", "deu")
private val ASKING_FOR_IT = setOf("preciso", "precisava", "quero", "queria", "gostaria", "vou", "posso")
private val COMING = setOf("ir", "vir", "comparecer", "chegar")
/** "Não vai dar pra eu ir". */
private const val COMING_REACH = 4
private val MOVE_ORDERS = setOf("remarca", "remarque", "reagenda", "reagende", "adia", "adie")
private val DOUBTS = setOf("se", "que")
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

/**
 * "Quero mudar o horário da minha escova", "trocar minha progressiva pra sexta", "adiar": a cliente quer mexer num horário que já tem.
 * Como em [isAppointmentCommand], só abre a lista de agendamentos. [search] procura um serviço da casa, e só vale com [hasBooking]:
 * sem horário marcado, "mudar minha escova" continua sendo busca. "Trocar minha escova por corte" e "mudar pra outra manicure" não são
 * isso: ela quer outro serviço ou outra pessoa.
 */
internal suspend fun asksToMoveBooking(text: String, hasBooking: Boolean = true, search: suspend (String) -> NameSearch): Boolean =
    text.split(CLAUSE_END).any { clauseAsksToMove(it, hasBooking, search) }

private suspend fun clauseAsksToMove(clause: String, hasBooking: Boolean, search: suspend (String) -> NameSearch): Boolean {
    val words = writtenWords(clause)
    val verb = words.indexOfFirst { it in MOVE_COMMANDS || it in CHANGE_VERBS || it in PASS_VERBS }
    if (verb < 0) return false
    val rest = words.drop(verb + 1)
    if (words.take(verb).takeLast(REFUSAL_REACH).any { it in REFUSALS } || rest.lastOrNull() in REFUSALS) return false
    if (words[verb] in MOVE_COMMANDS) {
        return isAppointmentCommand(clause) || rest.any { it in MINE || it in BOOKING_WORDS } || refusalIsTheReason(words, verb)
    }
    val turn = rest.indices.firstOrNull { i ->
        val next = rest.getOrNull(i + 1)
        rest[i] in TO && next != "mim" || rest[i] in INSTEAD_OF && next != "favor"
    } ?: rest.size
    val subject = rest.take(turn)
    val toAnotherTime = rest.getOrNull(turn) in TO && saysWhen(rest.drop(turn)) && !namesService(rest.drop(turn + 1), search)
    val head = subject.indexOfFirst { it !in BEFORE_SUBJECT }
    val mineFirst = subject.take(if (head < 0) subject.size else head).any { it in MINE }
    if (words[verb] in PASS_VERBS) {
        // "Me passa o horário" pergunta e "passar a progressiva no meu cabelo" marca; só "passar a minha ... para sexta" muda.
        val myBooking = head >= 0 && subject[head] in BOOKING_WORDS && subject.any { it in MINE }
        if (!toAnotherTime || !mineFirst && !myBooking) return false
    }
    if (head < 0) return toAnotherTime
    if (subject[head] in BOOKING_WORDS) return "funcionamento" !in subject
    // "Troca de esmalte" é serviço e "trocar de manicure" é outra pessoa, com ou sem dia.
    if (rest.first() in setOf("de", "do", "da") || subject[head] in NEW_LOOK) return false
    if (!toAnotherTime && (turn < rest.size || !mineFirst || subject.any { it in LOOK_OR_PERSON })) return false
    return hasBooking && found(subject.drop(head).takeWhile { it !in SERVICE_ENDS }, search).ids().isNotEmpty()
}

/** "Não vou poder ir" é motivo; "não vai ser preciso remarcar", "remarcar não dá" e "não sei se quero remarcar" não pedem nada. */
private fun refusalIsTheReason(words: List<String>, verb: Int): Boolean {
    val before = words.take(verb).dropLastWhile { it == "de" }
    val asks = words[verb] in MOVE_ORDERS || before.isEmpty() || before.last() in ASKING_FOR_IT && before.takeLast(REFUSAL_REACH).none { it in DOUBTS }
    return asks && words.indices.all { i ->
        words[i] !in REFUSALS || words[i] == "nao" && words.getOrNull(i + 1) in CANNOT_COME && words.drop(i + 2).take(COMING_REACH).any { it in COMING }
    }
}

private suspend fun found(words: List<String>, search: suspend (String) -> NameSearch): NameSearch =
    if (words.isEmpty()) NameSearch.NotASearch else search(words.joinToString(" "))

/** "Pro dia da noiva" é um serviço da casa, não um dia. */
private suspend fun namesService(target: List<String>, search: suspend (String) -> NameSearch): Boolean {
    if (found(target, search) is NameSearch.Found) return true
    val day = target.indexOfFirst { it !in SMALL_WORDS }
    return target.getOrNull(day) == "dia" && found(target.drop(day + 1), search).ids().isNotEmpty()
}

/** [words] começa em "para": o destino é um dia ou uma hora? Número sozinho não é: na tela, "muda pra 2" é a opção 2. */
private fun saysWhen(words: List<String>): Boolean {
    val at = (1 until words.size).firstOrNull { words[it] !in SMALL_WORDS } ?: return false
    val word = words[at]
    if (!word[0].isDigit()) return word in WHEN_WORDS
    val next = words.getOrNull(at + 1).orEmpty()
    return !word.all(Char::isDigit) || words[at - 1] in setOf("as", "pras") || next in HOUR_UNITS || next.firstOrNull()?.isDigit() == true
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
