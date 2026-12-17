package com.barberflow.app.mensagens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PixKeyTest {

    @Test
    fun `normalizes uppercase email to lowercase`() {
        assertEquals("barbearia.silva@exemplo.com", normalizePixKey("  Barbearia.Silva@Exemplo.COM  "))
    }

    @Test
    fun `normalizes cpf with dots hyphen or spaces to digits only`() {
        assertEquals("52998224725", normalizePixKey("529.982.247-25"))
        assertEquals("11144477735", normalizePixKey("111 444 777 35"))
        assertEquals("11144477735", normalizePixKey("11144477735"))
        // 3º dígito 9 também lê como celular (DDD 52): sem pontuação, recusa em vez de adivinhar.
        assertNull(normalizePixKey("52998224725"))
    }

    @Test
    fun `normalizes cnpj with slash dots and hyphen to digits only`() {
        assertEquals("11222333000181", normalizePixKey("11.222.333/0001-81"))
        assertEquals("11222333000181", normalizePixKey("11222333000181"))
    }

    @Test
    fun `normalizes mobile phone with ddd adding plus 55`() {
        assertEquals("+5534999991234", normalizePixKey("(34) 99999-1234"))
        assertEquals("+5534999991234", normalizePixKey("34 99999-1234"))
        assertEquals("+553432101234", normalizePixKey("(34) 3210-1234"))
        assertEquals("+5555999991234", normalizePixKey("(55) 99999-1234"))
    }

    @Test
    fun `preserves existing international plus prefix and country code`() {
        assertEquals("+5534999991234", normalizePixKey("+5534999991234"))
        assertEquals("+5534999991234", normalizePixKey("+55 (34) 99999-1234"))
        assertEquals("+5534999991234", normalizePixKey("5534999991234"))
        assertEquals("+15551234567", normalizePixKey("+1 (555) 123-4567"))
    }

    @Test
    fun `normalizes uppercase uuid random key to lowercase`() {
        assertEquals(
            "550e8400-e29b-41d4-a716-446655440000",
            normalizePixKey(" 550E8400-E29B-41D4-A716-446655440000 "),
        )
    }

    @Test
    fun `accepts unknown format without spaces up to 77 chars`() {
        assertEquals("pix-barbearia-01", normalizePixKey("  pix-barbearia-01  "))
        val maxLen = "a".repeat(77)
        assertEquals(maxLen, normalizePixKey(maxLen))
    }

    @Test
    fun `rejects empty oversized newline and spaced non phone text`() {
        assertNull(normalizePixKey(""))
        assertNull(normalizePixKey("   "))
        assertNull(normalizePixKey("a".repeat(78)))
        assertNull(normalizePixKey("chave@x.com\noutra"))
        assertNull(normalizePixKey("chave@x.com\r\noutra"))
        assertNull(normalizePixKey("chave@x.com\n"))
        assertNull(normalizePixKey("chave pix invalida"))
        assertNull(normalizePixKey("meu email@x.com"))
    }

    @Test
    fun `cpf or cnpj with wrong check digits is rejected instead of saved`() {
        assertNull(normalizePixKey("123.456.789-01"))
        assertNull(normalizePixKey("111.111.111-11"))
        assertNull(normalizePixKey("12.345.678/0001-99"))
    }

    @Test
    fun `plain eleven digits that are not a valid cpf but look like a cellphone become a phone key`() {
        assertEquals(false, isValidCpf("34999991234"))
        assertEquals("+5534999991234", normalizePixKey("34999991234"))
        assertNull(normalizePixKey("34333331234"))
    }

    @Test
    fun `describes the saved key so the owner can check it`() {
        assertEquals("E-mail", describePixKey("a@b.com"))
        assertEquals("Celular", describePixKey("+5534999991234"))
        assertEquals("CPF", describePixKey("52998224725"))
        assertEquals("CNPJ", describePixKey("11222333000181"))
        assertEquals("Chave aleatória", describePixKey("550e8400-e29b-41d4-a716-446655440000"))
    }

    @Test
    fun `eleven bare digits that are both a valid cpf and a cellphone are refused instead of guessed`() {
        assertEquals(true, isValidCpf("34999990059"))
        assertNull(normalizePixKey("34999990059"))
        assertNull(normalizePixKey("34 99999 0059"))
        // Com pontuação não há dúvida.
        assertEquals("+5534999990059", normalizePixKey("(34) 99999-0059"))
        assertEquals("+5534999990059", normalizePixKey("34 99999-0059"))
        assertEquals("34999990059", normalizePixKey("349.999.900-59"))
    }

    @Test
    fun `cnpj starting with zero needs punctuation`() {
        assertEquals(true, isValidCnpj("00000000000191"))
        assertNull(normalizePixKey("00000000000191"))
        assertEquals("00000000000191", normalizePixKey("00.000.000/0001-91"))
    }
}
