package com.barberflow.app.barbearia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceSuggestionsTest {

    @Test
    fun `salonServiceSuggestions returns full salon catalog in exact order when none exist`() {
        val expected = listOf(
            ServiceSuggestion("Corte feminino", 60),
            ServiceSuggestion("Corte masculino", 30),
            ServiceSuggestion("Escova curto", 40),
            ServiceSuggestion("Escova longo", 60),
            ServiceSuggestion("Hidratação", 60),
            ServiceSuggestion("Coloração", 120),
            ServiceSuggestion("Retoque de raiz", 90),
            ServiceSuggestion("Mechas", 180),
            ServiceSuggestion("Progressiva", 180),
            ServiceSuggestion("Penteado", 60),
            ServiceSuggestion("Manicure", 40),
            ServiceSuggestion("Pedicure", 50),
            ServiceSuggestion("Mão e pé", 80),
            ServiceSuggestion("Esmaltação em gel", 60),
            ServiceSuggestion("Alongamento de unhas", 120),
            ServiceSuggestion("Design de sobrancelha", 30),
            ServiceSuggestion("Sobrancelha com henna", 45),
            ServiceSuggestion("Depilação buço", 15),
            ServiceSuggestion("Depilação perna inteira", 50),
            ServiceSuggestion("Maquiagem", 60),
            ServiceSuggestion("Limpeza de pele", 60),
        )

        assertEquals(expected, salonServiceSuggestions(emptyList()))
        assertEquals(21, salonServiceSuggestions(emptyList()).size)
    }

    @Test
    fun `salonServiceSuggestions hides existing services ignoring accents casing and extra spaces`() {
        val existing = listOf(
            "HIDRATACAO",
            "  coloração  ",
            "manicure",
            "MAO   E PE",
            "esmaltacao em gel",
            "DEPILACAO BUCO",
            "Serviço personalizado",
            "   ",
        )

        val remaining = salonServiceSuggestions(existing)
        val remainingNames = remaining.map { it.name }

        assertEquals(
            listOf(
                "Corte feminino",
                "Corte masculino",
                "Escova curto",
                "Escova longo",
                "Retoque de raiz",
                "Mechas",
                "Progressiva",
                "Penteado",
                "Pedicure",
                "Alongamento de unhas",
                "Design de sobrancelha",
                "Sobrancelha com henna",
                "Depilação perna inteira",
                "Maquiagem",
                "Limpeza de pele",
            ),
            remainingNames,
        )
    }

    @Test
    fun `salonServiceSuggestions keeps every duration within domain bounds of 1 to 1440`() {
        val all = salonServiceSuggestions(emptyList())
        assertTrue(all.isNotEmpty())
        for (suggestion in all) {
            assertTrue("nome em branco em $suggestion", suggestion.name.isNotBlank())
            assertTrue(
                "duração fora de 1..1440 em $suggestion",
                suggestion.durationMinutes in 1..1440,
            )
            assertEquals(
                "duração deve ser aceita por parseDurationMinutes em $suggestion",
                suggestion.durationMinutes,
                parseDurationMinutes(suggestion.durationMinutes.toString()),
            )
        }
        val normalizedNames = all.map { normalizeSearchText(it.name) }
        assertEquals("não pode haver sugestões duplicadas", normalizedNames.size, normalizedNames.toSet().size)
    }

    @Test
    fun `salonServiceSuggestions returns empty list when all suggestions already exist`() {
        val allExistingUnaccented = salonServiceSuggestions(emptyList()).map {
            normalizeSearchText(it.name).uppercase()
        }
        assertTrue(salonServiceSuggestions(allExistingUnaccented).isEmpty())
    }

    @Test
    fun `salonServiceSuggestions collapses and trims non-breaking spaces in existing names`() {
        val existing = listOf(
            "Mão\u00A0e\u00A0pé",
            "\u00A0Coloração\u00A0",
            "Corte\u00A0\u00A0masculino",
            "Escova\u2007curto",
            "Hidratação\u202F",
        )

        val remainingNames = salonServiceSuggestions(existing).map { it.name }
        assertTrue("Corte feminino" in remainingNames)
        assertTrue("Mão e pé" !in remainingNames)
        assertTrue("Coloração" !in remainingNames)
        assertTrue("Corte masculino" !in remainingNames)
        assertTrue("Escova curto" !in remainingNames)
        assertTrue("Hidratação" !in remainingNames)
    }
}
