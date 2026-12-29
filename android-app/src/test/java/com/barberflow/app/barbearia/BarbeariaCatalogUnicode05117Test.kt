package com.barberflow.app.barbearia

import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.screens.hasUnsavedNewProChanges
import com.barberflow.app.screens.hasUnsavedProName
import com.barberflow.app.screens.hasUnsavedServiceEdits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BarbeariaCatalogUnicode05117Test {
    private val invisibleOrSpaceInputs = listOf(
        "\u00A0\u3000",
        "\u2007",
        "\u202F",
        "\u200D",
        "\u2009\u2003",
        " \u00A0\u200B\u200D\uFE0F\u3000 ",
    )

    @Test
    fun `catalog normalization duplicates and suggestions align with unicode spaces`() {
        assertEquals("corte masculino", normalizeCatalogName("Corte\u3000\u2003Masculino"))
        assertEquals(
            "corte masculino",
            normalizeCatalogName("\u2009Corte\u205F\u1680Masculino\u3000"),
        )

        val services = listOf(
            ServiceEntity("s1", "Corte Masculino", 30, 3_500L, active = true),
        )
        assertTrue(hasDuplicateServiceName("Corte\u3000\u2003Masculino", services))
        assertFalse(
            hasDuplicateServiceName("Corte\u3000\u2003Masculino", services, excludingId = "s1"),
        )

        val professionals = listOf(
            ProfessionalEntity("p1", "Ana Clara", active = true),
        )
        assertTrue(hasDuplicateProfessionalName("\u2009Ana\u3000\u2003Clara\u202F", professionals))
        assertFalse(
            hasDuplicateProfessionalName(
                "\u2009Ana\u3000\u2003Clara\u202F",
                professionals,
                excludingId = "p1",
            ),
        )

        val remainingNames = salonServiceSuggestions(listOf("Corte\u3000\u2003Masculino"))
            .map { it.name }
        assertTrue("Corte masculino" !in remainingNames)
        assertTrue("Corte feminino" in remainingNames)
    }

    @Test
    fun `trimCatalogName and hasCatalogNameText strip invisible-only inputs and keep zwj emojis`() {
        for (input in invisibleOrSpaceInputs) {
            assertFalse("hasCatalogNameText: ${input.map { it.code }}", hasCatalogNameText(input))
            assertEquals("trimCatalogName: ${input.map { it.code }}", "", trimCatalogName(input))
        }

        assertEquals("Corte", trimCatalogName("\u00A0Corte\u3000"))
        assertEquals("Corte", trimCatalogName("\u200BCorte\u200F"))
        assertEquals("Corte", trimCatalogName("\u0007Corte\u001F"))
        assertEquals(
            "Ana \uD83D\uDC68\u200D\uD83D\uDC69",
            trimCatalogName("\u00A0Ana \uD83D\uDC68\u200D\uD83D\uDC69\u3000"),
        )
        assertEquals("\u2702\uFE0F", trimCatalogName("\u2702\uFE0F"))
        assertTrue(hasCatalogNameText("\u2702\uFE0F"))
    }

    @Test
    fun `parsePriceResult parsePriceCents and parseDurationMinutes handle unicode spaces`() {
        assertEquals(PriceParseResult.Valid(3_500L), parsePriceResult("\u200935,00\u3000"))
        assertEquals(3_500L, parsePriceCents("\u200935,00\u3000"))
        assertEquals(PriceParseResult.Valid(3_500L), parsePriceResult("R$\u300035,00"))
        assertEquals(PriceParseResult.Valid(3_500L), parsePriceResult("R$\u008535,00"))
        assertEquals(PriceParseResult.Valid(3_500L), parsePriceResult("R$\u1680\u205F35,00"))
        assertEquals(
            PriceParseResult.Valid(125_050L),
            parsePriceResult("\u2009r$\u2003\u30001.250,50\u202F"),
        )
        assertEquals(PriceParseResult.Invalid, parsePriceResult("\u2009\u3000\u200D"))
        assertEquals(PriceParseResult.Invalid, parsePriceResult("R$\u2009\u3000"))
        assertEquals(PriceParseResult.Invalid, parsePriceResult("1\u2009250"))
        assertEquals(PriceParseResult.ExceedsMax, parsePriceResult("\u2009100.000,00\u3000"))

        assertEquals(30, parseDurationMinutes("\u200930\u3000"))
        assertNull(parseDurationMinutes("\u00A0\u3000\u200D"))
    }

    @Test
    fun `hasUnsavedServiceEdits ignores unicode blanks and surrounding spaces`() {
        for (blank in invisibleOrSpaceInputs) {
            assertFalse(hasUnsavedServiceEdits(null, blank, "30", "30,00"))
        }
        assertFalse(hasUnsavedServiceEdits(null, "", "\u200930\u3000", "\u200930,00\u3000"))
        assertTrue(hasUnsavedServiceEdits(null, "", "30", "\u200935,00\u3000"))
        assertTrue(hasUnsavedServiceEdits(null, "", "\u00A0\u3000", "30,00"))
        assertTrue(hasUnsavedServiceEdits(null, "", "30", "\u00A0\u3000"))
        assertTrue(hasUnsavedServiceEdits(null, "\u00A0Corte\u3000", "30", "30,00"))

        val saved = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        assertFalse(
            hasUnsavedServiceEdits(
                saved = saved,
                name = "\u00A0Corte\u3000",
                duration = "\u200930\u3000",
                price = "\u200935,00\u3000",
            ),
        )
        assertFalse(hasUnsavedServiceEdits(saved, "Corte", "30", "R$\u300035,00"))
        assertTrue(hasUnsavedServiceEdits(saved, "corte", "30", "35,00"))
        assertTrue(hasUnsavedServiceEdits(saved, "C\u00F3rte", "30", "35,00"))
        for (blank in invisibleOrSpaceInputs) {
            assertTrue(hasUnsavedServiceEdits(saved, blank, "30", "35,00"))
        }

        val invisibleSaved = ServiceEntity("s2", "\u200D", 30, 3_500L, active = true)
        assertFalse(hasUnsavedServiceEdits(invisibleSaved, "\u00A0\u3000", "30", "35,00"))
        assertFalse(hasUnsavedServiceEdits(invisibleSaved, "\u200D", "30", "35,00"))
    }

    @Test
    fun `hasUnsavedNewProChanges and hasUnsavedProName ignore unicode blanks and outer spaces`() {
        for (blank in invisibleOrSpaceInputs) {
            assertFalse(
                hasUnsavedNewProChanges(
                    sheetOpen = true,
                    name = blank,
                    servicesDirty = false,
                    selectedServiceIds = setOf("s1"),
                    defaultServiceIds = setOf("s1"),
                ),
            )
            assertFalse(
                hasUnsavedProName(
                    hasSelectedProfessional = true,
                    editName = blank,
                    effectiveSavedName = "",
                ),
            )
            assertTrue(
                hasUnsavedProName(
                    hasSelectedProfessional = true,
                    editName = blank,
                    effectiveSavedName = "Corte",
                ),
            )
        }

        assertTrue(
            hasUnsavedNewProChanges(
                sheetOpen = true,
                name = "\u00A0Ana\u3000",
                servicesDirty = false,
                selectedServiceIds = setOf("s1"),
                defaultServiceIds = setOf("s1"),
            ),
        )
        assertTrue(
            hasUnsavedNewProChanges(
                sheetOpen = true,
                name = "\u00A0\u3000",
                servicesDirty = true,
                selectedServiceIds = setOf("s1"),
                defaultServiceIds = setOf("s1", "s2"),
            ),
        )
        assertFalse(
            hasUnsavedNewProChanges(
                sheetOpen = false,
                name = "Ana",
                servicesDirty = true,
                selectedServiceIds = emptySet(),
                defaultServiceIds = setOf("s1"),
            ),
        )

        assertFalse(hasUnsavedProName(true, "\u00A0Corte\u3000", "Corte"))
        assertFalse(hasUnsavedProName(true, "\u2007Corte\u202F", "Corte"))
        assertTrue(hasUnsavedProName(true, "corte", "Corte"))
        assertFalse(
            hasUnsavedProName(
                hasSelectedProfessional = true,
                editName = "\u00A0Ana \uD83D\uDC68\u200D\uD83D\uDC69\u3000",
                effectiveSavedName = "Ana \uD83D\uDC68\u200D\uD83D\uDC69",
            ),
        )
        assertFalse(hasUnsavedProName(false, "Ana", "Corte"))
    }
}
