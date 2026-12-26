package com.barberflow.app.contatos

import com.barberflow.app.data.MessagingBindingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NomeWhatsAppTest {
    @Test
    fun `name key ignores case spaces and invisible marks but keeps accents`() {
        assertEquals("andré souza", contactNameKey("  André   SOUZA "))
        // Espaço sem quebra (U+00A0), espaço fino sem quebra (U+202F) e tabulação viram um espaço só.
        assertEquals("andré souza", contactNameKey("André\u00A0\u00A0Souza"))
        assertEquals("andré souza", contactNameKey("André\u202F\tSouza"))
        // Marcas invisíveis que o WhatsApp e o Android põem em volta do nome.
        assertEquals("andré souza", contactNameKey("\u202AAndré\u200E Souza\u202C"))
        assertEquals("andré souza", contactNameKey("\uFEFFAndré\u200F Souza\u2066\u2069"))
        assertEquals("andré souza", contactNameKey("André \u200E Souza"))
        // Acento NÃO sai: Andre e André são pessoas diferentes para o robô.
        assertNotEquals(contactNameKey("Andre Souza"), contactNameKey("André Souza"))
        // A mesma letra composta ou decomposta dá a mesma chave (NFC).
        assertEquals(contactNameKey("Andr\u00E9"), contactNameKey("Andre\u0301"))
        // Minúscula em pt-BR (o "I" vira "i" comum, nunca o "ı" do turco).
        assertEquals("irmão", contactNameKey("IRMÃO"))
        assertEquals("", contactNameKey("   \u200E  "))
    }

    @Test
    fun `phone-like, tilde, blank and Conversa labels never match`() {
        assertFalse(isMatchableLabel("+55 34 99877-1203"))
        assertFalse(isMatchableLabel("\u202A+55\u00A034\u00A099877-1203\u202C"))
        assertFalse(isMatchableLabel("(34) 99811-2020"))
        assertFalse(isMatchableLabel("34998771203"))
        assertFalse(isMatchableLabel("~Thiago"))
        assertFalse(isMatchableLabel("\u200E~ Thiago"))
        assertFalse(isMatchableLabel("  ~"))
        assertFalse(isMatchableLabel(""))
        assertFalse(isMatchableLabel("   "))
        assertFalse(isMatchableLabel("\u200E\u200F"))
        assertFalse(isMatchableLabel("Conversa"))
        assertFalse(isMatchableLabel("  conversa  "))
        assertFalse(isMatchableLabel("CONVERSA"))
        // Nomes de verdade casam, mesmo com número ou "conversa" no meio.
        assertTrue(isMatchableLabel("Thiago"))
        assertTrue(isMatchableLabel("André Souza"))
        assertTrue(isMatchableLabel("Mãe"))
        assertTrue(isMatchableLabel("Distribuidora Gelo 24h"))
        assertTrue(isMatchableLabel("Conversa Fiada Bar"))
        assertTrue(isMatchableLabel("João 2"))
    }

    @Test
    fun `origin codec round trips contatos name and alias and leaves whatsapp and null untouched`() {
        assertNull(encodeOrigem(OrigemCliente.Manual))
        assertEquals("whatsapp", encodeOrigem(OrigemCliente.Robo))
        assertEquals(OrigemCliente.Manual, decodeOrigem(null))
        assertEquals(OrigemCliente.Robo, decodeOrigem("whatsapp"))

        assertEquals("contatos", encodeOrigem(OrigemCliente.Contatos()))
        assertEquals(OrigemCliente.Contatos(), decodeOrigem("contatos"))

        val comNome = OrigemCliente.Contatos(nomeNoWhatsApp = "Diego Costa")
        assertEquals("contatos\u2063Diego Costa", encodeOrigem(comNome))
        assertEquals(comNome, decodeOrigem(encodeOrigem(comNome)))

        val comApelido = OrigemCliente.Contatos(nomeNoWhatsApp = "Diego Costa", apelido = "Dieguinho")
        assertEquals("contatos\u2063Diego Costa\u2063Dieguinho", encodeOrigem(comApelido))
        assertEquals(comApelido, decodeOrigem(encodeOrigem(comApelido)))

        // Só o apelido (o nome no WhatsApp ainda não foi lido): o campo do nome fica vazio, mas a posição se mantém.
        val soApelido = OrigemCliente.Contatos(apelido = "Dieguinho")
        assertEquals(soApelido, decodeOrigem(encodeOrigem(soApelido)))

        // Acento e nome longo voltam inteiros; o separador invisível dentro de um nome nunca corrompe os campos.
        val acentuado = OrigemCliente.Contatos(nomeNoWhatsApp = "Mãe", apelido = "Dona Zé")
        assertEquals(acentuado, decodeOrigem(encodeOrigem(acentuado)))
        val comSeparador = OrigemCliente.Contatos(nomeNoWhatsApp = "A\u2063B", apelido = "C")
        assertEquals(OrigemCliente.Contatos(nomeNoWhatsApp = "AB", apelido = "C"), decodeOrigem(encodeOrigem(comSeparador)))

        // Nome em branco é o mesmo que não ter nome.
        assertEquals("contatos", encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "  ", apelido = "")))
        // O que não é nosso nunca vira "whatsapp" (o limite de 2 horários só vale para ele): cai em cadastro à mão.
        assertEquals(OrigemCliente.Manual, decodeOrigem("contatosX"))
        assertEquals(OrigemCliente.Manual, decodeOrigem("qualquer outra coisa"))
    }

    @Test
    fun `origin codec carries the contact key hash and still reads the old formats`() {
        val hash = preBlockId("k-diego")
        val completo = OrigemCliente.Contatos(nomeNoWhatsApp = "Diego Costa", apelido = "Dieguinho", chaveHash = hash)
        assertEquals("contatos\u2063Diego Costa\u2063Dieguinho\u2063$hash", encodeOrigem(completo))
        assertEquals(completo, decodeOrigem(encodeOrigem(completo)))

        // Sem apelido, e sem nome: as posições dos campos se mantêm.
        val semApelido = OrigemCliente.Contatos(nomeNoWhatsApp = "Diego Costa", chaveHash = hash)
        assertEquals("contatos\u2063Diego Costa\u2063\u2063$hash", encodeOrigem(semApelido))
        assertEquals(semApelido, decodeOrigem(encodeOrigem(semApelido)))
        val soChave = OrigemCliente.Contatos(chaveHash = hash)
        assertEquals("contatos\u2063\u2063\u2063$hash", encodeOrigem(soChave))
        assertEquals(soChave, decodeOrigem(encodeOrigem(soChave)))

        // Os formatos antigos continuam lendo, com a chave nula (cliente sem chave nunca é renomeado pela T14).
        assertEquals(OrigemCliente.Contatos("Diego Costa", "Dieguinho", null), decodeOrigem("contatos\u2063Diego Costa\u2063Dieguinho"))
        assertEquals(OrigemCliente.Contatos("Diego Costa", null, null), decodeOrigem("contatos\u2063Diego Costa"))
        assertEquals(OrigemCliente.Contatos(), decodeOrigem("contatos"))

        // O separador dentro do nome ou do apelido nunca engole nem corrompe a chave.
        val comSeparador = OrigemCliente.Contatos(nomeNoWhatsApp = "A\u2063B", apelido = "C\u2063D", chaveHash = hash)
        assertEquals(OrigemCliente.Contatos("AB", "CD", hash), decodeOrigem(encodeOrigem(comSeparador)))

        // Chave que não é um hash de marcador nem é gravada nem é lida.
        assertEquals("contatos\u2063X", encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "X", chaveHash = "lixo")))
        assertEquals(OrigemCliente.Contatos("X", null, null), decodeOrigem("contatos\u2063X\u2063\u2063lixo"))
        assertEquals("contatos", encodeOrigem(OrigemCliente.Contatos(chaveHash = hash.uppercase())))

        // A função da T13 grava o mesmo hash que o marcador usa.
        val contato = ContatoCelular(1L, "k-diego", "Diego Costa", emptyList())
        assertEquals(
            OrigemCliente.Contatos("Diego Costa", "Dieguinho", preBlockId("k-diego")),
            origemTrazidaDoContato(contato, "Diego Costa", "Dieguinho"),
        )
    }

    @Test
    fun `names are cut at 120 the same way for storing and comparing`() {
        val longo = "Maria " + "x".repeat(130)
        val cortado = requireNotNull(nomeParaOrigem(longo))
        assertEquals(120, cortado.length)
        assertEquals(cortado, (decodeOrigem(encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = longo))) as OrigemCliente.Contatos).nomeNoWhatsApp)
        // O corte que cai num espaço não deixa espaço na ponta.
        assertEquals("a".repeat(119), nomeParaOrigem("a".repeat(119) + " b"))
        assertNull(nomeParaOrigem("  \u2063 "))
    }

    @Test
    fun `preBlockId is deterministic, 64 hex and passes the backup id regex`() {
        val backupRegex = Regex("wa:[0-9a-f]{64}")
        val id = preBlockId("0r1-andre")
        assertTrue(id, backupRegex.matches(id))
        assertEquals(id, preBlockId("0r1-andre"))
        assertNotEquals(id, preBlockId("0r1-andre "))
        assertNotEquals(preBlockId("cliente:c1"), preBlockId("cliente:c2"))
        assertTrue(backupRegex.matches(preBlockId("")))
        assertTrue(backupRegex.matches(preBlockId("Mãe\u2063ação")))
        // Valor conhecido (SHA-256 de "bf-contato:abc"): a conta não pode mudar nunca, senão os marcadores já gravados somem.
        assertEquals(
            "wa:127046aab6189b1d342f9f76efb87b9f7a70c82d7095845004d055f2657d34af",
            preBlockId("abc"),
        )
    }

    @Test
    fun `isContactPreBlock is true only for blocked rows with lastSeenAt zero`() {
        val id = "wa:" + "a".repeat(64)
        fun row(blocked: Boolean, lastSeenAt: Long) =
            MessagingBindingEntity(id, "Mãe", null, paused = true, lastSeenAt = lastSeenAt, blocked = blocked)
        assertTrue(isContactPreBlock(row(blocked = true, lastSeenAt = 0L)))
        assertFalse(isContactPreBlock(row(blocked = true, lastSeenAt = 1L)))
        assertFalse(isContactPreBlock(row(blocked = false, lastSeenAt = 0L)))
        assertFalse(isContactPreBlock(row(blocked = false, lastSeenAt = 1_000L)))
    }

    @Test
    fun `invisible marks remove ZWSP and ZWNJ while preserving ZWJ`() {
        assertEquals("andré souza", contactNameKey("André\u200B \u200CSouza"))
        assertEquals("André Souza", contactDisplayName("\u200BAndré\u200C Souza\u200B"))
        assertTrue(contactDisplayName("Ana 👩\u200D💻").contains('\u200D'))
    }

    @Test
    fun `nomeParaOrigem truncates at 120 without splitting surrogate pairs`() {
        val withEmojiAtBorder = "a".repeat(119) + "😎"
        val cut = requireNotNull(nomeParaOrigem(withEmojiAtBorder))
        assertEquals("a".repeat(119), cut)
        assertFalse(cut.last().isHighSurrogate())
        assertEquals("a".repeat(118) + "😎", nomeParaOrigem("a".repeat(118) + "😎"))
    }

    @Test
    fun `nbsp figure space and narrow nbsp are normalized across display key phone and matchable checks`() {
        assertEquals("Maria Silva", contactDisplayName("Maria\u00A0Silva"))
        assertEquals("Maria Silva", contactDisplayName("\u202FMaria\u00A0\u2007Silva\u00A0"))
        assertEquals("+55 11 99999-9999", contactDisplayName("+55\u00A011\u00A099999-9999"))

        assertEquals("maria silva", contactNameKey("Maria\u00A0Silva"))
        assertEquals("maria silva", contactNameKey("\u202FMaria\u00A0\u2007Silva\u00A0"))
        assertEquals("+55 11 99999-9999", contactNameKey("+55\u00A011\u00A099999-9999"))

        assertTrue(pareceRotuloDeTelefone("+55\u00A011\u00A099999-9999"))
        assertFalse(pareceRotuloDeTelefone("Maria\u00A0Silva"))
        assertFalse(pareceRotuloDeTelefone("\u202FMaria\u00A0\u2007Silva\u00A0"))

        assertFalse(isMatchableLabel("+55\u00A011\u00A099999-9999"))
        assertTrue(isMatchableLabel("Maria\u00A0Silva"))
        assertTrue(isMatchableLabel("\u202FMaria\u00A0\u2007Silva\u00A0"))
    }
}
