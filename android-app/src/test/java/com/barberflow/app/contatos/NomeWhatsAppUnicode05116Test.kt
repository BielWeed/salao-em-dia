package com.barberflow.app.contatos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NomeWhatsAppUnicode05116Test {
    @Test
    fun `lone surrogates are dropped in display and probes while valid emoji pairs stay intact`() {
        assertEquals("", contactDisplayName("\uD83D"))
        assertEquals("", contactDisplayName("\uDE0A"))
        assertEquals("", contactDisplayName("\uDE0A\uD83D"))
        assertEquals("\uD83D\uDE0A", contactDisplayName("\uD83D\uD83D\uDE0A"))
        assertEquals("\uD83D\uDE0A", contactDisplayName("\uD83D\uDE0A\uDE0A"))
        assertEquals("Ana Bia", contactDisplayName("Ana\uD83D \uDE0ABia"))
        assertEquals("wa:0123", contactDisplayName("\uD83Dwa:0123"))
        assertEquals("Ana \uD83D\uDE0A", contactDisplayName("Ana \uD83D\uDE0A"))

        assertFalse(isReadableContactName("\uD83D"))
        assertFalse(isReadableContactName("\uDE0A"))
        assertFalse(isReadableDisplayName("\uD83D"))
        assertFalse(isReadableDisplayName("\uD83Dwa:0123"))
        assertFalse(isReadableDisplayName("w\uD83Da:0123"))
        assertFalse(isMatchableLabel("\uD83D"))
        assertFalse(isMatchableLabel("\uD83D~"))
        assertFalse(isMatchableLabel("\uD83DConversa"))

        assertTrue(isReadableContactName("Ana \uD83D\uDE0A"))
        assertTrue(isReadableDisplayName("Ana \uD83D\uDE0A"))
        assertTrue(isMatchableLabel("Ana \uD83D\uDE0A"))

        assertTrue(isIgnoredNameProbeCodePoint(0xD83D))
        assertTrue(isIgnoredNameProbeCodePoint(0xDE0A))
        assertFalse(isIgnoredNameProbeCodePoint(0x1F60A))
        assertEquals("wa:0123", stripIgnoredNameProbeCodePoints("\uD83Dwa:0123"))
        assertEquals("Ana \uD83D\uDE0A", stripIgnoredNameProbeCodePoints("Ana \uD83D\uDE0A"))
    }

    @Test
    fun `supplementary variation selectors VS17 to VS256 are ignored in probes without stripping real text`() {
        val vs17 = "\uDB40\uDD00" // U+E0100
        val vs256 = "\uDB40\uDDEF" // U+E01EF

        assertTrue(isIgnoredNameProbeCodePoint(0xE0100))
        assertTrue(isIgnoredNameProbeCodePoint(0xE01EF))
        assertFalse(isIgnoredNameProbeCodePoint(0xE00FF))
        assertFalse(isIgnoredNameProbeCodePoint(0xE01F0))

        assertFalse(isReadableContactName(vs17))
        assertFalse(isReadableContactName(vs256))
        assertFalse(isReadableDisplayName(vs17 + "wa:abc"))
        assertFalse(isReadableDisplayName("w" + vs256 + "a:abc"))
        assertFalse(isMatchableLabel(vs17 + "~"))
        assertFalse(isMatchableLabel(vs17 + "Conversa"))
        assertFalse(isMatchableLabel(vs256 + "Conversa"))

        assertEquals("漢$vs17", contactDisplayName("漢$vs17"))
        assertTrue(isReadableContactName("漢$vs17"))
        assertTrue(isMatchableLabel("漢$vs17"))
    }

    @Test
    fun `pareceRotuloDeTelefone ignores ZWJ variation selectors Unicode tags and lone surrogates`() {
        assertTrue(pareceRotuloDeTelefone("+55 11 99999\u200D-8888"))
        assertTrue(pareceRotuloDeTelefone("+55 11 99999\uFE0F-8888"))
        assertTrue(pareceRotuloDeTelefone("+55 11 99999\uDB40\uDC20-8888"))
        assertTrue(pareceRotuloDeTelefone("+55 11 99999\uDB40\uDD00-8888"))
        assertTrue(pareceRotuloDeTelefone("+55 11 99999\uD83D-8888"))

        assertFalse(pareceRotuloDeTelefone("Maria"))
        assertFalse(pareceRotuloDeTelefone("Maria\u200D"))
        assertFalse(pareceRotuloDeTelefone("\u200D\uFE0F\uDB40\uDC20"))
        assertFalse(pareceRotuloDeTelefone("1234\u200D567"))

        assertFalse(isMatchableLabel("+55 11 99999\u200D-8888"))
        assertFalse(isMatchableLabel("+55 11 99999\uDB40\uDC20-8888"))
    }

    @Test
    fun `campoOrigem trims Unicode and ASCII control spaces at edges and after the 120 cut`() {
        assertEquals("Ana", nomeParaOrigem("\u00A0Ana\u00A0"))
        assertEquals("Ana", nomeParaOrigem("\u202FAna\u202F"))
        assertEquals("Ana", nomeParaOrigem("\u0085Ana\u0085"))
        assertEquals("Ana", nomeParaOrigem("\u0007Ana\u0007"))
        assertNull(nomeParaOrigem("\u00A0\u202F\u0085"))
        assertNull(nomeParaOrigem("\u00A0\uD83D\u202F"))

        assertEquals("A".repeat(119), nomeParaOrigem("A".repeat(119) + "\u00A0Silva"))
        assertEquals("A".repeat(119), nomeParaOrigem("A".repeat(119) + "\u202FSilva"))
        assertEquals("A".repeat(119), nomeParaOrigem("A".repeat(119) + "\u0085Silva"))
        assertEquals("A".repeat(118), nomeParaOrigem("A".repeat(118) + "\u00A0\u202FSilva"))
        assertEquals("A".repeat(120), nomeParaOrigem("\u00A0" + "A".repeat(120) + "\u202F"))

        val codificado = encodeOrigem(
            OrigemCliente.Contatos(nomeNoWhatsApp = "\u00A0Ana\u202F", apelido = "\u0085Aninha\u00A0"),
        )
        assertEquals("contatos\u2063Ana\u2063Aninha", codificado)
        assertEquals(OrigemCliente.Contatos(nomeNoWhatsApp = "Ana", apelido = "Aninha"), decodeOrigem(codificado))
        assertEquals(
            "contatos\u2063" + "A".repeat(119),
            encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "A".repeat(119) + "\u00A0Silva")),
        )
        assertEquals(
            "contatos",
            encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "\u00A0\u202F\u0085", apelido = "\u0085")),
        )
    }

    @Test
    fun `encodeOrigem and decodeOrigem preserve normal names valid emojis and contact hash`() {
        val hash = preBlockId("k-unicode-05116")
        val origem = OrigemCliente.Contatos(nomeNoWhatsApp = "Ana \uD83D\uDE0A", apelido = "Aninha", chaveHash = hash)
        val codificado = encodeOrigem(origem)
        assertEquals("contatos\u2063Ana \uD83D\uDE0A\u2063Aninha\u2063$hash", codificado)
        assertEquals(origem, decodeOrigem(codificado))
        assertEquals(OrigemCliente.Manual, decodeOrigem(encodeOrigem(OrigemCliente.Manual)))
        assertEquals(OrigemCliente.Robo, decodeOrigem(encodeOrigem(OrigemCliente.Robo)))
    }
}
