package com.barberflow.app.barbearia

import com.barberflow.app.contatos.isMatchableLabel
import com.barberflow.app.contatos.pareceRotuloDeTelefone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientPhoneUnicode05116Test {
    private val invisiblePrefixes = listOf(
        "\uFE0F", // VS16
        "\uDB40\uDD00", // U+E0100 (VS17)
        "\u3164", // Hangul Filler
        "\u2800", // Braille Pattern Blank
        "\uFFA0", // Halfwidth Hangul Filler
        "\u115F", // Hangul Choseong Filler
        "\u17B4", // Khmer Vowel Inherent AQ
        "\u034F", // Combining Grapheme Joiner
        "\u20E3", // Combining Enclosing Keycap
    )

    @Test
    fun `stripPhoneInvisibleAndControls handles variation selectors keycap and fillers`() {
        val foreign = "+1 297 123 4567"
        val shortForeign = "+376 123 456"
        val brNoDdd = "+55 99999-9999"

        for (prefix in invisiblePrefixes) {
            val raw = "$prefix$foreign"
            val codePointHex = Character.codePointAt(prefix, 0).toString(16)
            val label = "prefixo U+$codePointHex"

            assertEquals(label, foreign, stripPhoneInvisibleAndControls(raw))
            assertEquals(label, foreign, formatPhone(raw))
            assertEquals(label, foreign, limitClientPhone(raw))
            assertTrue(label, isValidClientPhone(raw))
            assertEquals(label, "12971234567", phoneComparisonKey(raw))
            assertTrue(label, phonesMatchForComparison(raw, "+1 297 123 4567"))
            assertTrue(label, phonesMatchForComparison(raw, "001 297 123 4567"))
            assertFalse(label, phonesMatchForComparison(raw, "(12) 97123-4567"))
            assertFalse(label, phonesMatchForComparison(raw, "97123-4567"))
            assertTrue(label, phoneMatchesDigitQuery(raw, "+1 297"))
            assertTrue(label, phoneMatchesDigitQuery(raw, "001 297"))
            assertTrue(label, hasCompletePhoneKey("$prefix$shortForeign"))
            assertTrue(label, pareceRotuloDeTelefone(raw))
            assertFalse(label, isMatchableLabel(raw))

            val bypass = "$prefix$brNoDdd"
            assertFalse(label, isValidClientPhone(bypass))
            assertEquals(label, "", phoneComparisonKey(bypass))
            assertEquals(
                label,
                "Com +55, coloque o DDD: por exemplo +55 34 99999-9999.",
                clientPhoneErrorText(bypass),
            )
        }
    }

    @Test
    fun `stripPhoneInvisibleAndControls rejects invisible-only and keeps emoji fast path`() {
        val emojiPhone = "99999-1234 \uD83D\uDE00"
        assertSame(emojiPhone, stripPhoneInvisibleAndControls(emojiPhone))

        val onlyIgnored = "\uFE0F\uDB40\uDD00\u3164\u2800\uFFA0\u115F\u17B4\u034F\u20E3"
        assertEquals("", stripPhoneInvisibleAndControls(onlyIgnored))
        assertEquals("", formatPhone(onlyIgnored))
        assertFalse(isValidClientPhone(onlyIgnored))
    }
}
