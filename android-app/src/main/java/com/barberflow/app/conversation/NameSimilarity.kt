package com.barberflow.app.conversation

import java.text.Normalizer
import java.util.Locale

/*
 * Compara o que o cliente escreveu com os nomes do cardápio. Kotlin puro, sem nada do app: Adega, Rango, Barber e Salão
 * usam cópias deste arquivo (só a linha do pacote muda). Não sabe de estoque, preço, idade nem horário.
 * Regras e casos: docs/adega/busca-por-nome-0456.md e NameSimilarityCases.kt.
 */

/** Um item: nome, tipo como a loja escreveu ("Cervejas", "Pastéis") e outros textos (descrição, opções). */
data class NameEntry(
    val id: String,
    val name: String,
    val group: String,
    val extraTexts: List<String> = emptyList(),
)

/** Resultado da busca. As listas vêm na ordem para mostrar. */
sealed interface NameMatch {
    /** Um item só. [exact] falso = erro de escrita ou outro gênero ("Adriana" para "Adriano"): pergunte "você quis dizer?". */
    data class Clear(val id: String, val exact: Boolean = true) : NameMatch

    /** O nome serve para mais de um. */
    data class Several(val ids: List<String>) : NameMatch

    /** Só lembra: "é uma dessas opções?". No máximo [MAX_MAYBE]. */
    data class Maybe(val ids: List<String>) : NameMatch

    /** O cliente escreveu o tipo; [group] é a categoria que serve de título ou de saída. */
    data class Type(val ids: List<String>, val group: String) : NameMatch

    /** Achou também (ou só) nos outros textos; quem tem a palavra no nome vem primeiro. */
    data class Related(val ids: List<String>) : NameMatch

    data object None : NameMatch
}

const val MAX_QUERY_LETTERS = 60
const val MAX_MAYBE = 5

private const val WITHOUT = "sem"
private val CONNECTORS = setOf(
    "e", "de", "da", "do", "das", "dos", "com", "para", "pra", "pro", "em", "no", "na", "nos", "nas", "a", "o", "as", "os", "ao", "aos",
)
private val LIST_LINKS = setOf("e", "ou", "nem")
private val NEGATIONS = setOf("nao", "nem", "nunca", "exceto", "livre", WITHOUT)
private val COMBINING_MARKS = Regex("\\p{Mn}+")
private val NOT_WORD = Regex("[^a-z0-9]+")
private val CLAUSE_END = Regex("[.,;:()\\n]|\\bmas\\b")
private val LINK = Regex("://|\\bwww\\.|\\w\\.(com|net|org|br|app|io|me|ly)\\b")
private val AMOUNT = Regex("(\\d+)([a-z]+)")

/** `KIN`: mesma palavra com outro gênero. Vale como certa para achar, mas não é o que foi escrito. */
private enum class Level { NO, DOUBT, CLOSE, KIN, STRONG }

/**
 * Procura [text] em [entries]. [ignoredWords] são palavras ou expressões de apoio ("quero", "por favor"); [detailWords] são
 * embalagem e tamanho, que ajudam a escolher mas não atrapalham quando não estão no nome; [equivalents] são grupos de palavras
 * ou expressões que o app declara iguais.
 *
 * [sizeWords] é lista FIXA de tamanho e embalagem, nunca palavras tiradas do catálogo: "açúcar" de uma embalagem "Sem açúcar" viraria
 * tamanho, e "sem álcool/açúcar" acharia a bebida que contém açúcar. */
fun findByName(
    text: String,
    entries: List<NameEntry>,
    ignoredWords: Set<String> = emptySet(),
    detailWords: Set<String> = emptySet(),
    equivalents: List<Set<String>> = emptyList(),
    sizeWords: Set<String> = emptySet(),
): NameMatch {
    val synonyms = Synonyms(equivalents)
    val query = synonyms.apply(recognizedTokens(text, ignoredWords))
    if (query.isEmpty()) return NameMatch.None
    val items = entries.map { Item(it, synonyms) }
    val words = ArrayList<String>()
    val without = ArrayList<String>()
    var i = 0
    while (i < query.size) {
        if (query[i] == WITHOUT) query.getOrNull(++i)?.let(without::add) else words += query[i]
        i++
    }
    // "Sem X" filtra antes de tudo: sem nenhum item escrito assim, nada mais serve (alergia, álcool).
    val allowed = items.filter { item -> without.all(item::saysWithout) }
    if (allowed.isEmpty() || (words.isEmpty() && without.isEmpty())) return NameMatch.None
    val sizes = sizeWords.flatMap(::tokens).toSet()
    // "Sem gás 500 ml": o tamanho não é nome de nada, quem decide é o "sem".
    val onlySize = without.isNotEmpty() && words.all { it in sizes || it.all(Char::isDigit) }
    if (words.isEmpty() || onlySize) return single(allowed) ?: NameMatch.Related(allowed.map { it.entry.id })
    // Com "sem", palavra que só está na descrição não vale: "sem glúten/lactose" acharia o bolo que "contém lactose".
    val found = Search(allowed, joinSplitWords(words, items), if (without.isEmpty()) detailWords else sizeWords, namesOnly = without.isNotEmpty()).run()
    return if (found is NameMatch.Type && without.isNotEmpty() && found.ids.size == 1) NameMatch.Clear(found.ids[0]) else found
}

/** As palavras de [text] que a busca usa; procurar por elas dá o mesmo resultado que procurar pelo texto. Vazio = nada a procurar. */
fun recognizedQuery(text: String, ignoredWords: Set<String> = emptySet()): String =
    recognizedTokens(text, ignoredWords).joinToString(" ")

private fun recognizedTokens(text: String, ignoredWords: Set<String>): List<String> {
    if (text.length > MAX_QUERY_LETTERS || LINK.containsMatchIn(text.lowercase(Locale.ROOT))) return emptyList()
    val ignored = ignoredWords.map(::tokens).filter { it.isNotEmpty() && WITHOUT !in it }.sortedByDescending { it.size }
    var current = repeatWithout(text, ignored.map { it.first() }.toSet()).filterNot { it in CONNECTORS }
    while (true) {
        val next = ignored.fold(current) { list, phrase -> replacePhrase(list, phrase, null) }
        // Repetir o "sem" pode passar do limite, e o resultado precisa caber numa nova busca.
        if (next.size == current.size) return current.takeIf { it.sumOf(String::length) + it.size <= MAX_QUERY_LETTERS + 1 }.orEmpty()
        current = next
    }
}

/**
 * "Sem glúten e lactose" nega as duas: vira "sem glúten sem lactose". Na dúvida nega, porque pode ser alergia. "Com", número
 * ou palavra de [stops] ("quero") encerram a negação.
 */
private fun repeatWithout(text: String, stops: Set<String>): List<String> {
    val list = tokens(text.replace(",", " e "))
    val out = ArrayList<String>()
    var denying = false
    list.forEachIndexed { i, word ->
        val before = list.getOrNull(i - 1)
        when {
            word == WITHOUT -> denying = true
            word in stops || word == "com" || word == "mas" || word[0].isDigit() -> denying = false
            denying && word !in CONNECTORS && word !in LIST_LINKS && before != WITHOUT &&
                list.subList(0, i).takeLastWhile { it in CONNECTORS || it in LIST_LINKS }.any { it in LIST_LINKS } -> out += WITHOUT
        }
        if (word !in LIST_LINKS || word in CONNECTORS) out += word
    }
    return out
}

private fun tokens(text: String): List<String> =
    COMBINING_MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFD), "").lowercase(Locale.ROOT)
        .split(NOT_WORD).filter { it.isNotEmpty() }

private fun replacePhrase(list: List<String>, phrase: List<String>, replacement: String?): List<String> {
    if (list.size < phrase.size) return list
    val out = ArrayList<String>(list.size)
    var i = 0
    while (i < list.size) {
        if (i + phrase.size <= list.size && phrase.indices.all { same(list[i + it], phrase[it]) }) {
            replacement?.let(out::add)
            i += phrase.size
        } else {
            out += list[i++]
        }
    }
    return out
}

private class Synonyms(groups: List<Set<String>>) {
    private val rules = groups.flatMap { group ->
        // O grupo todo vira a primeira forma; assim o erro de escrita ainda se compara com uma palavra de verdade.
        val phrases = group.map { phrase -> tokens(phrase).filterNot { it in CONNECTORS } }.filter { it.isNotEmpty() }
        val name = phrases.firstOrNull()?.joinToString("").orEmpty()
        phrases.map { it to name }
    }.sortedByDescending { it.first.size }

    fun apply(list: List<String>): List<String> =
        rules.fold(list) { current, (phrase, name) -> replacePhrase(current, phrase, name) }
}

private class Item(val entry: NameEntry, synonyms: Synonyms) {
    private val nameTokens = tokens(entry.name)
    private val sideStart = nameTokens.indexOf("com").let { if (it <= 0) nameTokens.size else it }
    val whole = synonyms.apply(nameTokens.filterNot { it in CONNECTORS })
    val main = positive(synonyms.apply(content(nameTokens.take(sideStart))))
    val side = positive(synonyms.apply(content(nameTokens.drop(sideStart))))
    private val groupTokens = tokens(entry.group)
    val topics = positive(synonyms.apply(content(groupTokens)))
    private val clauses = entry.extraTexts.flatMap { text ->
        text.lowercase(Locale.ROOT).split(CLAUSE_END).map { synonyms.apply(content(tokens(it))) }
    }
    private val extras = clauses.flatMap { clause -> clause.takeWhile { it !in NEGATIONS } }.map(::family).toSet()

    fun inExtras(word: String): Boolean = family(word) in extras

    /** "Cervejas sem álcool" vale para todos dela; "Cervejas com e sem álcool" e "Sucos e cervejas sem álcool" não garantem nada. */
    private val groupClause = synonyms.apply(content(groupTokens)).takeIf {
        topics.size <= 1 && "com" !in groupTokens && groupTokens.getOrNull(groupTokens.indexOf(WITHOUT) - 1) !in LIST_LINKS
    }.orEmpty()

    fun saysWithout(word: String): Boolean = (clauses + listOf(whole, groupClause)).any { clause ->
        clause.indices.any { i ->
            clause[i] == WITHOUT && clause.getOrNull(i + 1)?.let(::family) == family(word) && clause.take(i).none { it in NEGATIONS }
        }
    }

    /** O item cita [word] sem ser num "sem": "contém açúcar". */
    fun mayContain(word: String): Boolean = !saysWithout(word) && clauses.any { clause -> clause.any { same(it, word) } }

    private fun content(list: List<String>) = list.filterNot { it in CONNECTORS }

    /** No nome, "sem" nega só a palavra seguinte: "Suco sem açúcar" não é açúcar. */
    private fun positive(list: List<String>) = list.filterIndexed { i, word -> word != WITHOUT && list.getOrNull(i - 1) != WITHOUT }
}

/** "heine ken" vira "heineken" quando só o nome colado existe. */
private fun joinSplitWords(words: List<String>, items: List<Item>): List<String> {
    if (words.size < 2) return words
    val known = items.flatMap { it.main + it.side }.map(::family).toSet()
    val out = ArrayList<String>()
    var i = 0
    while (i < words.size) {
        val next = words.getOrNull(i + 1)
        if (next != null && family(words[i] + next) in known && (family(words[i]) !in known || family(next) !in known)) {
            out += words[i] + next
            i += 2
        } else {
            out += words[i++]
        }
    }
    return out
}

private class Search(private val items: List<Item>, words: List<String>, detailWords: Set<String>, private val namesOnly: Boolean) {
    private val details = detailWords.flatMap(::tokens).toSet()
    private val optional: List<String>
    private val required: List<String>

    init {
        val (detail, rest) = words.withIndex().partition { (i, word) ->
            word in details || AMOUNT.matchEntire(word)?.let { it.groupValues[2] in details } == true ||
                (word.all(Char::isDigit) && words.getOrNull(i + 1) in details)
        }
        required = (rest.ifEmpty { detail }).map { it.value }
        optional = if (rest.isEmpty()) emptyList() else detail.map { it.value }
    }

    private inner class Hit(val item: Item) {
        val mainLevels = required.map { word -> item.main.best(word) }
        val sideLevels = required.map { word -> item.side.best(word) }
        val inGroup = required.map { word -> item.topics.any { same(word, it) } }
        val levels: List<Level>
        val fits: Boolean
        val details = optional.count { word -> item.main.best(word) >= Level.KIN || item.side.best(word) >= Level.KIN }

        init {
            val names = required.indices.map { maxOf(mainLevels[it], sideLevels[it]) }
            val anchored = names.any { it >= Level.KIN }
            levels = required.mapIndexed { i, word ->
                when {
                    inGroup[i] -> Level.STRONG
                    // Com uma palavra certa no mesmo nome, a outra pode estar mais errada: "Stella Arton".
                    anchored && names[i] < Level.CLOSE && item.main.any { nearEnd(word, it) } -> Level.CLOSE
                    anchored && names[i] == Level.DOUBT -> Level.CLOSE
                    else -> names[i]
                }
            }
            fits = levels.all { it >= Level.CLOSE } && mainLevels.any { it >= Level.DOUBT } &&
                (mainLevels.any { it >= Level.CLOSE })
        }

        val exact get() = levels.all { it == Level.STRONG }
        val sure get() = levels.all { it >= Level.KIN }
        val isWholeName get() = item.whole.map(::singular) == required.map(::singular)
        val related get() = !namesOnly && required.indices.all { levels[it] >= Level.KIN || item.inExtras(required[it]) } &&
            required.any { item.inExtras(it) }
        val points get() = levels.sumOf { it.ordinal }
    }

    private val hits = items.map(::Hit)

    fun run(): NameMatch {
        byType(::same)?.let { return it }
        val named = best(hits.filter { it.fits })
        if (named.any { it.sure }) return byName(named)
        byType { word, topic -> level(word, topic) >= Level.CLOSE }?.let { return it }
        if (named.isNotEmpty()) return byName(named)
        val related = hits.filter { it.related }
        if (related.isNotEmpty()) return NameMatch.Related(related.map { it.item.entry.id })
        return maybe()
    }

    private fun byName(named: List<Hit>): NameMatch {
        val whole = named.singleOrNull()?.takeIf { it.item.whole.map(::family) == required.map(::family) }
        val others = if (whole != null) emptyList() else hits.filter { it.related && it !in named }
        val ids = (named + others).map { it.item.entry.id }
        return when {
            others.isNotEmpty() -> NameMatch.Related(ids)
            named.size == 1 -> NameMatch.Clear(ids[0], named[0].exact)
            else -> NameMatch.Several(ids)
        }
    }

    /**
     * Os que têm mais palavras da embalagem no nome e, entre eles, os sem erro de escrita. O outro gênero só sai quando o
     * cliente escreveu um nome inteiro ("Adriana" e não "Adriano"); "vegetariana" acha também o hambúrguer vegetariano.
     */
    private fun best(fitting: List<Hit>): List<Hit> {
        val most = fitting.maxOfOrNull { it.details } ?: return emptyList()
        val top = fitting.filter { it.details == most }
        val sure = top.filter { it.sure }.ifEmpty { return top }
        return if (sure.any { it.isWholeName }) sure.filter { it.exact } else sure
    }

    /**
     * Uma palavra só, que é assunto de alguma categoria. Categoria de um assunto vem inteira; de vários ("Refrigerantes e
     * Águas"), só os itens com a palavra no nome, ou inteira quando nenhum tem.
     */
    private fun byType(matches: (String, String) -> Boolean): NameMatch? {
        val word = required.singleOrNull() ?: return null
        val groups = items.filter { item -> item.topics.any { matches(word, it) } }.groupBy { it.entry.group }
        if (groups.isEmpty()) return null
        val named = items.filter { item -> item.main.any { same(word, it) } }.toSet()
        val single = groups.filterValues { it[0].topics.size == 1 }
        val chosen = items.filter { item ->
            item in named || item.entry.group in single || groups[item.entry.group]?.none { it in named } == true
        }
        if (single.isEmpty() && chosen.size == 1 && chosen[0] in named) return NameMatch.Clear(chosen[0].entry.id)
        return NameMatch.Type(chosen.map { it.entry.id }, (single.keys.firstOrNull() ?: groups.keys.first()))
    }

    private fun maybe(): NameMatch {
        // "Cerveja sem álcool/açúcar": o que não casou pode ser mais uma coisa a evitar, e o item diz que tem.
        val safe = hits.filterNot { hit ->
            namesOnly && required.indices.any { hit.levels[it] < Level.CLOSE && hit.item.mayContain(required[it]) }
        }
        val near = safe.filter { hit -> hit.levels.any { it >= Level.CLOSE } || hit.levels.all { it >= Level.DOUBT } }
            .sortedByDescending { it.points }.take(MAX_MAYBE)
        return if (near.isEmpty()) NameMatch.None else NameMatch.Maybe(near.map { it.item.entry.id })
    }
}

private fun single(items: List<Item>): NameMatch? = items.singleOrNull()?.let { NameMatch.Clear(it.entry.id) }

/** Melhor acerto de [word] num nome; palavras vizinhas coladas também contam ("cocacola"). */
private fun List<String>.best(word: String): Level {
    val alone = maxOfOrNull { level(word, it) } ?: Level.NO
    return maxOf(alone, zipWithNext { a, b -> level(word, a + b) }.maxOrNull() ?: Level.NO)
}

private fun same(a: String, b: String): Boolean = family(a) == family(b)

private fun level(word: String, target: String): Level {
    if (same(word, target)) return if (singular(word) == singular(target)) Level.STRONG else Level.KIN
    val shorter = minOf(word.length, target.length)
    if (shorter < 4 || word.any(Char::isDigit) || target.any(Char::isDigit)) return Level.NO
    val a = sound(word)
    val b = sound(target)
    if (minOf(a.length, b.length) < 4) return Level.NO
    return when {
        shorter >= 5 && a == b -> Level.CLOSE
        shorter >= 8 && editDistance(family(word), family(target), 2) <= 2 -> Level.CLOSE
        editDistance(a, b, 1) <= 1 -> Level.DOUBT
        else -> Level.NO
    }
}

private fun nearEnd(word: String, target: String): Boolean =
    word.commonPrefixWith(target).length >= 4 && editDistance(word, target, 2) <= 2

/** Tira plural e, com 5+ letras antes dele, o gênero: vegetarianos = vegetariana; pães = pão; pastéis = pastel. */
private fun family(word: String): String {
    val one = singular(word)
    return if (one.length >= 6 && !one.endsWith("ao") && (one.endsWith("a") || one.endsWith("o"))) one.dropLast(1) else one
}

private fun singular(word: String): String {
    if (word.length < 3 || word.any(Char::isDigit)) return word
    return when {
        word.length > 3 && (word.endsWith("oes") || word.endsWith("aes") || word.endsWith("aos")) -> word.dropLast(3) + "ao"
        word.length > 4 && (word.endsWith("eis") || word.endsWith("ais") || word.endsWith("ois")) -> word.dropLast(2) + "l"
        word.length > 4 && word.endsWith("ns") -> word.dropLast(2) + "m"
        word.length > 4 && (word.endsWith("res") || word.endsWith("zes")) -> word.dropLast(2)
        word.length > 3 && word.endsWith("s") && !word.endsWith("ss") -> word.dropLast(1)
        else -> word
    }
}

/** Como a palavra soa: letras que a pessoa troca ao escrever viram a mesma (serveja, vodca, eineken, amendoin). */
private fun sound(word: String): String {
    val out = StringBuilder()
    val base = singular(word).replace("ph", "f").replace("ch", "x").replace("lh", "li").replace("nh", "ni").replace("h", "")
        .replace("qu", "k")
    base.forEachIndexed { i, c ->
        val next = base.getOrNull(i + 1)
        val letter = when (c) {
            'c' -> if (next == 'e' || next == 'i') 's' else 'k'
            'q' -> 'k'
            'z' -> 's'
            'y' -> 'i'
            'w' -> 'v'
            'm' -> if (next == null || next == 'p' || next == 'b') 'n' else 'm'
            else -> c
        }
        if (out.isEmpty() || out.last() != letter) out.append(letter)
    }
    return out.toString()
}

/** Letras trocadas, a mais, a menos ou invertidas entre [a] e [b]; acima de [limit] devolve `limit + 1`. */
internal fun editDistance(a: String, b: String, limit: Int): Int {
    if (kotlin.math.abs(a.length - b.length) > limit) return limit + 1
    var beforeLast = IntArray(0)
    var last = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        val row = IntArray(b.length + 1)
        row[0] = i
        for (j in 1..b.length) {
            val change = if (a[i - 1] == b[j - 1]) 0 else 1
            row[j] = minOf(last[j] + 1, row[j - 1] + 1, last[j - 1] + change)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) row[j] = minOf(row[j], beforeLast[j - 2] + 1)
        }
        if (row.min() > limit) return limit + 1
        beforeLast = last
        last = row
    }
    return minOf(last[b.length], limit + 1)
}
