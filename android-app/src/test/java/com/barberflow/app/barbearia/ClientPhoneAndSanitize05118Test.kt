package com.barberflow.app.barbearia

import com.barberflow.app.data.ClientEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientPhoneAndSanitize05118Test {
    private val supplementaryLetter = "\uD835\uDC00" // U+1D400 (MATHEMATICAL BOLD CAPITAL A)
    private val supplementaryEmoji = "\uD83D\uDE00" // U+1F600 (não é letra)
    private val expectedPhoneError =
        "Informe de 8 a 15 dígitos, sem letras, ou deixe em branco."

    @Test(timeout = 30_000)
    fun `phone helpers reject supplementary UTF-16 letters while allowing non-letter emoji`() {
        val letterSamples = listOf(
            supplementaryLetter,
            "3499123456$supplementaryLetter",
            "${supplementaryLetter}3499123456",
            "34991${supplementaryLetter}23456",
            "+55 34 99123-4567 $supplementaryLetter",
            "+55 99999-9999$supplementaryLetter",
            "+55 34 99999-99990$supplementaryLetter",
            "0055 99999-9999$supplementaryLetter",
            "0055 34 99999-99990$supplementaryLetter",
        )
        for (raw in letterSamples) {
            assertFalse("isValidClientPhone deve recusar $raw", isValidClientPhone(raw))
            assertEquals(
                "clientPhoneErrorText para $raw",
                expectedPhoneError,
                clientPhoneErrorText(raw),
            )
        }

        assertEquals(
            "3499123456$supplementaryLetter",
            formatPhone("3499123456$supplementaryLetter"),
        )
        assertEquals(
            "${supplementaryLetter}3499123456",
            formatPhone("${supplementaryLetter}3499123456"),
        )
        assertEquals(
            "+5534991234567$supplementaryLetter",
            formatPhone("+5534991234567$supplementaryLetter"),
        )

        // Controle positivo: emoji suplementar não-letra continua sem acionar erro de letra.
        assertTrue(isValidClientPhone("3499123456$supplementaryEmoji"))
        assertEquals("(34) 9912-3456", formatPhone("3499123456$supplementaryEmoji"))
        assertEquals(
            "Com +55, coloque o DDD: por exemplo +55 34 99999-9999.",
            clientPhoneErrorText("+55 99999-9999$supplementaryEmoji"),
        )
        // Controle de filler Lo: removido antes da checagem de letra.
        assertEquals(
            "Com +55, coloque o DDD: por exemplo +55 34 99999-9999.",
            clientPhoneErrorText("+55 99999-9999\u3164"),
        )
        // Controle de delimitador mantido em formatPhone.
        assertEquals("34991234567,123", formatPhone("34991234567,123"))
    }

    @Test(timeout = 30_000)
    fun `formatDuplicatePhoneWarning strips C0 DEL and bidi while preserving ZWJ`() {
        assertEquals(
            "Já existe um cliente com esse telefone: Maria.",
            formatDuplicatePhoneWarning("\u0000Maria\u0007"),
        )
        assertEquals(
            "Já existe um cliente com esse telefone: Maria.",
            formatDuplicatePhoneWarning("\u001B \u200EMaria\u007F \u00A0"),
        )
        assertEquals(
            "Já existe um cliente com esse telefone: Maria.",
            formatDuplicatePhoneWarning("Ma\u0000ri\u0007a\u001B\u007F\u200E"),
        )
        assertEquals(
            "Já existe um cliente com esse telefone: .",
            formatDuplicatePhoneWarning("\u0000\u0007\u001B\u007F\u200E"),
        )
        val withZwj = "Ana \uD83D\uDC69\u200D\uD83D\uDCBB"
        assertEquals(
            "Já existe um cliente com esse telefone: $withZwj.",
            formatDuplicatePhoneWarning("\u0007$withZwj\u200E\u007F"),
        )
    }

    @Test(timeout = 30_000)
    fun `sortClientsForDisplay sanitizes C0 DEL and bidi before trimming and tie-breaking`() {
        val ordered = sortClientsForDisplay(
            listOf(
                ClientEntity("c3", "\u001B \u200ECarlos\u007F", ""),
                ClientEntity("c2", "\u0000\u0007\u001B\u007F\u200EBruno", ""),
                ClientEntity("c1", "André", ""),
            ),
        )
        assertEquals(listOf("c1", "c2", "c3"), ordered.map { it.id })

        // Sem sanitizar, \u0000 < \u0007 inverteria o desempate exato para [b, a].
        val tieBreakDirty = sortClientsForDisplay(
            listOf(
                ClientEntity("b", "\u0000\u200EAna", ""),
                ClientEntity("a", "\u0007\u001B\u007FAna", ""),
            ),
        )
        assertEquals(listOf("a", "b"), tieBreakDirty.map { it.id })

        // Sem sanitizar antes do trim, \u0000 impediria aparar \u00A0 e venceria "Ana".
        val trimUnblocked = sortClientsForDisplay(
            listOf(
                ClientEntity("b", "\u0000\u00A0Ana", ""),
                ClientEntity("a", "Ana", ""),
            ),
        )
        assertEquals(listOf("a", "b"), trimUnblocked.map { it.id })

        // Só C0/DEL/bidi: ambos sanitizam para "" e desempatam por id (a antes de b).
        val emptyAfterSanitize = sortClientsForDisplay(
            listOf(
                ClientEntity("b", "\u0000\u0007", ""),
                ClientEntity("a", "\u001B\u007F\u200E", ""),
            ),
        )
        assertEquals(listOf("a", "b"), emptyAfterSanitize.map { it.id })
    }
}
