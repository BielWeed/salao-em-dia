package com.barberflow.app.mensagens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PixKeyTest {

    @Test
    fun `email is lowercased and must look like an email`() {
        assertEquals("barbearia.silva@exemplo.com", normalizePixKey("  Barbearia.Silva@Exemplo.COM  "))
        assertNull(normalizePixKey("meu email@x.com"))
        assertNull(normalizePixKey("a@@b.com"))
        assertNull(normalizePixKey("@b.com"))
        assertNull(normalizePixKey("semponto@exemplo"))
    }

    @Test
    fun `random key uuid is lowercased`() {
        assertEquals("550e8400-e29b-41d4-a716-446655440000", normalizePixKey(" 550E8400-E29B-41D4-A716-446655440000 "))
    }

    @Test
    fun `cpf with mask is accepted only with valid check digits`() {
        assertEquals("52998224725", normalizePixKey("529.982.247-25"))
        assertEquals("34999990059", normalizePixKey("349.999.900-59"))
        assertNull(normalizePixKey("123.456.789-01"))
        assertNull(normalizePixKey("111.111.111-11"))
    }

    @Test
    fun `bare cpf that cannot be a cellphone is accepted`() {
        assertEquals("11144477735", normalizePixKey("11144477735"))
        assertEquals("11144477735", normalizePixKey("111 444 777 35"))
    }

    @Test
    fun `eleven digits that read both as cpf and cellphone are refused in every unmasked spelling`() {
        assertTrue(isValidCpf("34999990059"))
        assertTrue(isValidCpf("52998224725"))
        listOf("34999990059", "34 99999 0059", "34 9 9999-0059", "3499999-0059", "34 99999-0059", "34-99999-0059", "52998224725", "529 982 247-25")
            .forEach { assertNull(it, normalizePixKey(it)) }
    }

    @Test
    fun `cellphone in common spellings becomes plus 55`() {
        listOf("(34) 99999-1234", "(34)99999-1234", "34 99999-1234", "34 9 9999-1234", "34999991234", "3499999-1234", "+55 (34) 99999-1234", "+5534999991234", "5534999991234", "55 34 99999-1234")
            .forEach { assertEquals(it, "+5534999991234", normalizePixKey(it)) }
        // Com parênteses não há dúvida, mesmo quando os dígitos também fechariam CPF.
        assertEquals("+5534999990059", normalizePixKey("(34) 99999-0059"))
        assertEquals("+5534999990059", normalizePixKey("+55 34 99999-0059"))
        assertEquals("+553432101234", normalizePixKey("(34) 3210-1234"))
        assertEquals("+15551234567", normalizePixKey("+1 (555) 123-4567"))
    }

    @Test
    fun `invalid phones are refused`() {
        assertNull(normalizePixKey("(34) 8999-12345"))
        assertNull(normalizePixKey("(04) 99999-1234"))
        assertNull(normalizePixKey("99999-1234"))
    }

    @Test
    fun `cnpj with mask or bare digits, numeric or alphanumeric`() {
        assertEquals("11222333000181", normalizePixKey("11.222.333/0001-81"))
        assertEquals("11222333000181", normalizePixKey("11222333000181"))
        assertEquals("00000000000191", normalizePixKey("00.000.000/0001-91"))
        assertNull(normalizePixKey("00000000000191"))
        assertNull(normalizePixKey("12.345.678/0001-99"))
        assertEquals("12ABC34501DE35", normalizePixKey("12.abc.345/01de-35"))
    }

    @Test
    fun `anything outside the five key types is refused`() {
        listOf("", "   ", "a".repeat(78), "chave@x.com\noutra", "chave@x.com\r\n", "chave pix invalida", "pix-barbearia-01", "123456789")
            .forEach { assertNull(it, normalizePixKey(it)) }
    }

    @Test
    fun `describes the saved key so the owner can check it`() {
        assertEquals("E-mail", describePixKey("a@b.com"))
        assertEquals("Celular", describePixKey("+5534999991234"))
        assertEquals("CPF", describePixKey("52998224725"))
        assertEquals("CNPJ", describePixKey("11222333000181"))
        assertEquals("CNPJ", describePixKey("12ABC34501DE35"))
        assertEquals("Chave aleatória", describePixKey("550e8400-e29b-41d4-a716-446655440000"))
    }

    @Test
    fun `malformed emails are refused`() {
        listOf("barbearia@gmail.", "barbearia@.com", "barbearia@gmail..com", ".barbearia@gmail.com", "barba..ria@gmail.com", "barbearia@gmail.c", "barbearia@-gmail.com")
            .forEach { assertNull(it, normalizePixKey(it)) }
        assertEquals("joao.silva+pix@barbearia-centro.com.br", normalizePixKey("Joao.Silva+Pix@Barbearia-Centro.com.BR"))
    }

    @Test
    fun `plus 55 follows the brazilian phone rules`() {
        assertNull(normalizePixKey("+55 (04) 99999-1234"))
        assertNull(normalizePixKey("+55 (34) 8999-12345"))
        assertEquals("+5534999991234", normalizePixKey("+55 (34) 99999-1234"))
        assertEquals("+553432101234", normalizePixKey("+55 34 3210-1234"))
    }

    @Test
    fun `plus 55 without area code is refused instead of reading 55 as the area code`() {
        assertNull(normalizePixKey("+55 99999-1234"))
        assertNull(normalizePixKey("+55 3210-1234"))
        assertNull(normalizePixKey("+5599999-1234"))
    }

    @Test
    fun `foreign phone starting with zero after plus is refused`() {
        assertNull(normalizePixKey("+034 99999-1234"))
        assertNull(normalizePixKey("+00123456789"))
        assertEquals("+351912345678", normalizePixKey("+351 912 345 678"))
    }

    @Test
    fun `alphanumeric cnpj pasted without mask is accepted only with valid check digits`() {
        assertEquals("12ABC34501DE35", normalizePixKey("12ABC34501DE35"))
        assertEquals("12ABC34501DE35", normalizePixKey(" 12abc34501de35 "))
        assertNull(normalizePixKey("12ABC34501DE36"))
        assertNull(normalizePixKey("ABCDEFGHIJKLMN"))
    }
}
