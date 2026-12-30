package com.barberflow.app.conversation

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Testes da tabela completa do desenho, propriedades invariantes. */
class NameSimilarityTest {

    @Test
    fun `all table cases from design pass`() {
        val failures = NameSimilarityCases.ALL.mapNotNull { case ->
            runCatching { assertMatchesExpected(case.text, case.expected, runCase(case)) }.exceptionOrNull()?.message
        }
        assertTrue(failures.joinToString("\n", prefix = "${failures.size} caso(s):\n"), failures.isEmpty())
    }

    @Test
    fun `catalog order never changes Clear results`() {
        val clearCases = NameSimilarityCases.ALL.filter { case -> runCase(case) is NameMatch.Clear }
        assertTrue("deve haver casos Clear na tabela", clearCases.isNotEmpty())

        for (case in clearCases) {
            val baseline = runCase(case) as NameMatch.Clear
            val reversed = findByName(
                text = case.text,
                entries = case.entries.reversed(),
                ignoredWords = case.ignoredWords,
                detailWords = case.detailWords,
                equivalents = case.equivalents,
            )
            assertEquals("Ordem invertida mudou Clear para texto=\"${case.text}\"", baseline, reversed)

            for (seed in 1L..5L) {
                val shuffledEntries = case.entries.shuffled(Random(seed))
                val shuffled = findByName(
                    text = case.text,
                    entries = shuffledEntries,
                    ignoredWords = case.ignoredWords,
                    detailWords = case.detailWords,
                    equivalents = case.equivalents,
                )
                assertEquals("Ordem embaralhada (seed=$seed) mudou Clear para texto=\"${case.text}\"", baseline, shuffled)
            }
        }
    }

    @Test
    fun `recognizedQuery is equivalent and within 60 chars in all table cases`() {
        for (case in NameSimilarityCases.ALL) {
            val expected = runCase(case)
            val recognized = recognizedQuery(case.text, case.ignoredWords)
            assertTrue(
                "recognizedQuery passou de 60 letras para texto=\"${case.text}\": \"$recognized\" (${recognized.length})",
                recognized.length <= 60,
            )
            assertEquals(
                "recognizedQuery não é idempotente para texto=\"${case.text}\"",
                recognized,
                recognizedQuery(recognized, case.ignoredWords),
            )
            val fromRecognized = findByName(
                text = recognized,
                entries = case.entries,
                ignoredWords = case.ignoredWords,
                detailWords = case.detailWords,
                equivalents = case.equivalents,
            )
            assertEquals(
                "recognizedQuery divergiu para texto=\"${case.text}\" (recognized=\"$recognized\")",
                expected,
                fromRecognized,
            )
        }
    }

    @Test
    fun `500 generated names and random texts never throw and preserve invariants`() {
        val rng = Random(20261230L)
        val generated = generateEntries(500, rng)
        val reversed = generated.reversed()
        val ignored = NameSimilarityCases.DRINK_IGNORED_WORDS
        val details = NameSimilarityCases.DRINK_DETAIL_WORDS
        val randomTexts = generateRandomQueries(250, generated, rng)

        for (query in randomTexts) {
            val match = findByName(query, generated, ignored, details)
            val recognized = recognizedQuery(query, ignored)
            assertTrue("recognizedQuery > 60 para texto=\"$query\"", recognized.length <= 60)
            assertEquals("recognizedQuery não idempotente para texto=\"$query\"", recognized, recognizedQuery(recognized, ignored))

            val matchFromRecognized = findByName(recognized, generated, ignored, details)
            assertEquals("recognizedQuery divergiu em texto aleatório=\"$query\"", match, matchFromRecognized)

            when (match) {
                is NameMatch.Several -> assertTrue("Several de um para texto=\"$query\"", match.ids.size > 1)
                is NameMatch.Maybe -> assertTrue("Maybe > 5 para texto=\"$query\"", match.ids.size in 1..5)
                is NameMatch.Clear -> {
                    val onReversed = findByName(query, reversed, ignored, details)
                    assertEquals("Ordem mudou Clear nos 500 nomes para texto=\"$query\"", match, onReversed)
                }
                is NameMatch.Type, is NameMatch.Related, NameMatch.None -> Unit
            }
        }
    }

    @Test
    fun `only maybe is capped at 5`() {
        val tenSameName = (1..10).map { i -> NameEntry("same-$i", "Carne", "Grupo $i") }
        val several = findByName("carne", tenSameName)
        assertEquals(NameMatch.Several((1..10).map { "same-$it" }), several)

        val tenFourLetter = (1..10).map { i -> NameEntry("four-$i", "Skol", "Cervejas $i") }
        val maybe = findByName("scol", tenFourLetter)
        assertEquals(NameMatch.Maybe((1..5).map { "four-$it" }), maybe)

        val tenInType = (1..10).map { i -> NameEntry("beer-$i", "Marca$i", "Cervejas") }
        val type = findByName("cerveja", tenInType)
        assertEquals(NameMatch.Type((1..10).map { "beer-$it" }, "Cervejas"), type)

        val eightRelated = (1..8).map { i ->
            NameEntry("rel-$i", "Prato$i", "Pratos", extraTexts = listOf("receita vegetariana"))
        }
        val related = findByName("vegetariano", eightRelated)
        assertEquals(NameMatch.Related((1..8).map { "rel-$it" }), related)
    }

    @Test
    fun `unmatched extra word that is neither support nor detail prevents Clear`() {
        val cases = listOf("stella desconhecida", "brahma espacial", "coca inventada", "heineken especial")
        for (text in cases) {
            val actual = findByName(
                text = text,
                entries = NameSimilarityCases.DRINK_CATALOG,
                ignoredWords = NameSimilarityCases.DRINK_IGNORED_WORDS,
                detailWords = NameSimilarityCases.DRINK_DETAIL_WORDS,
                equivalents = NameSimilarityCases.DRINK_EQUIVALENTS,
            )
            assertFalse("Palavra sem casa não pode dar Clear para texto=\"$text\": $actual", actual is NameMatch.Clear)
        }
    }

    @Test
    fun `osa distance handles transposition and early cutoff`() {
        assertEquals(0, editDistance("brahma", "brahma", 2))
        assertEquals(1, editDistance("brhama", "brahma", 1))
        assertEquals(1, editDistance("ab", "ba", 1))
        assertTrue(editDistance("certeza", "cerveja", 1) > 1)
        assertEquals(2, editDistance("certeza", "cerveja", 2))
        assertTrue(editDistance("curta", "palavramuitolongaaqui", 2) > 2)
    }

    private fun runCase(case: NameSimilarityCase): NameMatch = findByName(
        text = case.text,
        entries = case.entries,
        ignoredWords = case.ignoredWords,
        detailWords = case.detailWords,
        equivalents = case.equivalents,
    )

    private fun assertMatchesExpected(text: String, expected: ExpectedNameMatch, actual: NameMatch) {
        val msg = "Caso falhou para texto=\"$text\": esperado=$expected, obtido=$actual"
        when (expected) {
            is ExpectedNameMatch.Clear -> {
                assertEquals(msg, expected.id, (actual as? NameMatch.Clear)?.id)
                expected.exact?.let { assertEquals(msg, it, (actual as NameMatch.Clear).exact) }
            }
            is ExpectedNameMatch.Several -> assertEquals(msg, NameMatch.Several(expected.ids), actual)
            is ExpectedNameMatch.Type -> assertEquals(msg, NameMatch.Type(expected.ids, expected.group), actual)
            is ExpectedNameMatch.Related -> assertEquals(msg, NameMatch.Related(expected.ids), actual)
            is ExpectedNameMatch.MaybeContaining -> {
                assertTrue(msg, actual is NameMatch.Maybe)
                val ids = (actual as NameMatch.Maybe).ids
                assertTrue(msg, expected.requiredId in ids)
                assertTrue(msg, ids.size <= 5)
                for (forbidden in expected.forbiddenIds) {
                    assertFalse(msg, forbidden in ids)
                }
            }
            ExpectedNameMatch.NotTypeAndNotClear -> {
                assertFalse(msg, actual is NameMatch.Type)
                assertFalse(msg, actual is NameMatch.Clear)
            }
            ExpectedNameMatch.NotClear -> assertFalse(msg, actual is NameMatch.Clear)
            ExpectedNameMatch.None -> assertEquals(msg, NameMatch.None, actual)
        }
    }

    private fun generateEntries(count: Int, rng: Random): List<NameEntry> {
        val syllables = listOf(
            "ba", "be", "bi", "bo", "ca", "ce", "co", "da", "de", "fa", "fe", "ga", "ge", "la", "le",
            "li", "lo", "ma", "me", "mi", "mo", "na", "no", "pa", "pe", "pi", "po", "ra", "re", "ri",
            "ro", "sa", "se", "so", "ta", "te", "ti", "to", "va", "ve", "za", "ção", "pão", "gás",
        )
        val groups = listOf(
            "Categoria Alfa", "Bebidas", "Comidas e Lanches", "Doces", "Salgados", "Especiais", "Sem Açúcar",
        )
        fun randomWord(): String = buildString {
            repeat(2 + rng.nextInt(3)) { append(syllables[rng.nextInt(syllables.size)]) }
        }
        return (1..count).map { i ->
            val name = when (i % 6) {
                0 -> "${randomWord()}-${randomWord()}"
                1 -> "${randomWord()} com ${randomWord()} e ${randomWord()}"
                2 -> "${randomWord()} sem ${randomWord()}"
                3 -> "${randomWord()} $i"
                else -> (0 until (1 + rng.nextInt(3))).joinToString(" ") { randomWord() }
            }
            val extras = if (i % 4 == 0) listOf("${randomWord()} ${randomWord()}") else emptyList()
            NameEntry(id = "gen-$i", name = name, group = groups[i % groups.size], extraTexts = extras)
        }
    }

    private fun generateRandomQueries(count: Int, entries: List<NameEntry>, rng: Random): List<String> {
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789áéíóúãõç -!?.,:/👍🍺\u200B\n\t"
        val queries = ArrayList<String>(count)
        queries.add("")
        queries.add("   ")
        queries.add("👍🍺🔥")
        queries.add("https://exemplo.com/teste")
        queries.add("www.loja.com.br")
        queries.add("a".repeat(61))
        queries.add("sem ")
        queries.add("quero uma lata")
        // Amostras reais de nomes do catálogo gerado para exercitar Clear / Several / Type / Maybe.
        repeat(40) {
            val e = entries[rng.nextInt(entries.size)]
            queries.add(e.name.take(55))
        }
        while (queries.size < count) {
            val len = rng.nextInt(90)
            val sb = StringBuilder(len)
            if (rng.nextInt(10) == 0) sb.append("sem ")
            repeat(len) { sb.append(alphabet[rng.nextInt(alphabet.length)]) }
            queries.add(sb.toString())
        }
        return queries
    }
}
