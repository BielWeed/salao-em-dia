package com.barberflow.app.mensagens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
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
        assertEquals("telefone de outro país", describePixKey("+5434999991234"))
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
    }

    @Test
    fun `area code 55 with an extra digit is refused instead of becoming another area code`() {
        listOf("(55) 99999-12340", "(55) 99999-123456", "( 55 ) 99999-12340", "55 99999-12340", "559999912340")
            .forEach { assertNull(it, normalizePixKey(it)) }
        assertEquals("+5555999991234", normalizePixKey("(55) 99999-1234"))
        assertEquals("+5555999991234", normalizePixKey("+55 (55) 99999-1234"))
        assertEquals("+5555999991234", normalizePixKey("55 (55) 99999-1234"))
        // Celular sem o 9 da frente.
        assertNull(normalizePixKey("(34) 9999-1234"))
    }

    @Test
    fun `landline is refused because the bank only accepts a cellphone and twelve digits never become one`() {
        listOf(
            "55 99234-56780", "559923456780", "55 98412-34567", "(55 99234-56780)", "55) 99234-56780", "(55) 99234-56780",
            "55-99234-56780", "55 99 3521-1234", "(55 99) 3521-1234",
        ).forEach { assertNull(it, normalizePixKey(it)) }
        listOf(
            "55 (99) 3521-1234", "(99) 3521-1234", "99 3521-1234", "+55 99 3521-1234", "(34) 3210-1234", " 3432101234 ",
            "+553432101234", "(55) 3210-1234",
        ).forEach {
            assertNull(it, normalizePixKey(it))
            assertTrue(it, isLandlinePixKey(it))
        }
        listOf("(34) 99999-1234", "(23) 3210-1234", "3210-1234", "529.982.247-25", "a@b.com", "(34) 9999-1234", "")
            .forEach { assertFalse(it, isLandlinePixKey(it)) }
        assertEquals("+5555992345678", normalizePixKey("55 99234-5678"))
        assertEquals("+5599992345678", normalizePixKey("55 99 99234-5678"))
    }

    @Test
    fun `extra digits after the hyphen are refused instead of shifting the number`() {
        listOf(
            "99234-56780", "+55 99234-56780", "55 3221-123456", "(55) 3221-123456", "+55 3221-123456", "99234 - 56780",
            "98412-34567", "+5598412-34567",
        ).forEach { assertNull(it, normalizePixKey(it)) }
        listOf("34-99999-1234", "34-999991234", "(34) 9-9999-1234", "34 - 99999 1234", "(34) 9-99991234")
            .forEach { assertEquals(it, "+5534999991234", normalizePixKey(it)) }
        assertEquals("+351912345678", normalizePixKey("+351 9123-45678"))
        assertEquals("11144477735", normalizePixKey("111444777-35"))
    }

    @Test
    fun `digits grouped in a way no phone is written are refused`() {
        listOf("55 193234-5678", "551932345678", "555 93234-5678", "(34) 9999-91234", "34 9999-91234", "(55) 9992-345678")
            .forEach { assertNull(it, normalizePixKey(it)) }
    }

    @Test
    fun `area codes that do not exist are refused`() {
        listOf("(23) 99999-1234", "(59) 3234-5678", "+55 20 99999-1234", "5236 3210-1234", "(52) 99999-1234")
            .forEach { assertNull(it, normalizePixKey(it)) }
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
    fun `plus sign with 55 missing is refused instead of becoming a foreign phone`() {
        listOf("+34 99999-1234", "+34999991234", "+(34) 99999-1234", "+534999991234", "+5 34 99999-1234", "+11 98765-4321",
            "+595 34 99999-1234", "+515 34 99999-1234", "+155 34 99999-1234")
            .forEach { assertNull(it, normalizePixKey(it)) }
        // DDD que não existe: não há celular daqui para confundir.
        assertEquals("+52999991234", normalizePixKey("+52 999 991 234"))
        assertEquals("+34612345678", normalizePixKey("+34 612 345 678"))
        assertEquals("+8613812345678", normalizePixKey("+86 138 1234 5678"))
    }

    @Test
    fun `cellphone in groups of three is accepted and an extra digit is still refused`() {
        listOf("34 999 991 234", "(34) 999-991-234", "(34) 999 991 234", "+55 34 999 991 234", "55 34 999-991-234")
            .forEach { assertEquals(it, "+5534999991234", normalizePixKey(it)) }
        listOf("34 999 991 2345", "34 9999 991 234", "34 999 9912 34", "+55 999 991 234", "999 991 234", "(34) 321 012 345")
            .forEach { assertNull(it, normalizePixKey(it)) }
        // 11 números que também fecham como CPF continuam sem leitura única.
        assertNull(normalizePixKey("34 999 990 059"))
    }

    @Test
    fun `alphanumeric cnpj pasted without mask is accepted only with valid check digits`() {
        assertEquals("12ABC34501DE35", normalizePixKey("12ABC34501DE35"))
        assertEquals("12ABC34501DE35", normalizePixKey(" 12abc34501de35 "))
        assertNull(normalizePixKey("12ABC34501DE36"))
        assertNull(normalizePixKey("ABCDEFGHIJKLMN"))
    }

    @Test
    fun `saved phone that can never receive a Pix is told apart from every key that still works`() {
        // Fixo, 8 números sem o 9 e DDD que não existe.
        listOf("+553432101234", "+553478121234", "+5520999991234", "+553499991234")
            .forEach { assertTrue(it, isUnpayableSavedPhone(it)) }
        listOf("+5534999991234", "52998224725", "529.982.247-25", "loja@barbearia.com", "+351912345678", "")
            .forEach { assertFalse(it, isUnpayableSavedPhone(it)) }

        // Sem o 55, um celular daqui vira telefone de outro país: pede para conferir, sem dizer que não vale.
        listOf("+34999991234", "+534999991234", "+595349999912345").forEach { assertTrue(it, mayBeMissing55(it)) }
        listOf("+5534999991234", "+553432101234", "+351912345678", "+12025550123", "52998224725", "loja@barbearia.com", "")
            .forEach { assertFalse(it, mayBeMissing55(it)) }
    }

    @Test
    fun `emails starting with plus are never classified as missing 55 or unpayable brazilian phone`() {
        val missing55FalseEmails = listOf(
            "+pix@semponto",
            "+pix@gmail.",
            "+@",
            "\u0085+pix@salao.com\u0085",
            "\u200E\u00A0+pix@semponto\u202F",
            "+pix@salao.com\n",
        )
        missing55FalseEmails.forEach {
            assertFalse("mayBeMissing55('$it')", mayBeMissing55(it))
            assertFalse("isUnpayableSavedPhone('$it')", isUnpayableSavedPhone(it))
        }

        val unpayableFalseEmails = listOf(
            "+55@semponto",
            "+55.pix@semponto",
            "+55 pix@salao.com",
            "\u0085+55@salao.com\u0085",
            "\u200E\u00A0+55@semponto\u202F",
            "+55@salao.com\n",
        )
        unpayableFalseEmails.forEach {
            assertFalse("isUnpayableSavedPhone('$it')", isUnpayableSavedPhone(it))
            assertFalse("mayBeMissing55('$it')", mayBeMissing55(it))
        }

        // Controles: e-mails válidos iniciados com '+' seguem aceitos e nunca disparam avisos de telefone.
        listOf(
            "+pix@salao.com" to "+pix@salao.com",
            "+55@salao.com" to "+55@salao.com",
            "+55.pix@salao.com" to "+55.pix@salao.com",
            "+Pix.Salao@Exemplo.COM" to "+pix.salao@exemplo.com",
        ).forEach { (raw, expected) ->
            assertEquals(raw, expected, normalizePixKey(raw))
            assertFalse("mayBeMissing55('$raw')", mayBeMissing55(raw))
            assertFalse("isUnpayableSavedPhone('$raw')", isUnpayableSavedPhone(raw))
            assertFalse("isForeignPhoneKey('$raw')", isForeignPhoneKey(raw))
        }

        // Controles: telefones BR válidos seguem aceitos sem aviso.
        listOf("+5534999991234", "\u200E+55 (34) 99999-1234\u00A0").forEach {
            assertEquals(it, "+5534999991234", normalizePixKey(it))
            assertFalse("mayBeMissing55('$it')", mayBeMissing55(it))
            assertFalse("isUnpayableSavedPhone('$it')", isUnpayableSavedPhone(it))
            assertFalse("isForeignPhoneKey('$it')", isForeignPhoneKey(it))
        }

        // Controles: telefones BR não pagáveis seguem sinalizados em isUnpayableSavedPhone.
        listOf(
            "+553432101234",
            "+553478121234",
            "+5520999991234",
            "+553499991234",
            "\u0085+5534999991234",
        ).forEach {
            assertTrue("isUnpayableSavedPhone('$it')", isUnpayableSavedPhone(it))
            assertFalse("mayBeMissing55('$it')", mayBeMissing55(it))
        }

        // Controles: possíveis telefones sem 55 seguem sinalizados em mayBeMissing55.
        listOf(
            "+34999991234",
            "+534999991234",
            "+595349999912345",
            "\u0085+34999991234",
        ).forEach {
            assertTrue("mayBeMissing55('$it')", mayBeMissing55(it))
            assertFalse("isUnpayableSavedPhone('$it')", isUnpayableSavedPhone(it))
        }

        // Controles: telefones estrangeiros válidos seguem sem aviso de falta de 55 ou telefone não pagável.
        listOf("+351912345678", "+12025550123").forEach {
            assertEquals(it, it, normalizePixKey(it))
            assertFalse("mayBeMissing55('$it')", mayBeMissing55(it))
            assertFalse("isUnpayableSavedPhone('$it')", isUnpayableSavedPhone(it))
            assertTrue("isForeignPhoneKey('$it')", isForeignPhoneKey(it))
        }
    }
}
