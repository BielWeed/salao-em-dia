package com.barberflow.app.mensagens

import org.junit.Assert.assertEquals
import org.junit.Test

class PixKeyDescribe05100Test {

    @Test
    fun `masked cpf with fourteen characters is described as cpf instead of cnpj`() {
        assertEquals(14, "529.982.247-25".length)
        assertEquals("CPF", describePixKey("529.982.247-25"))
        assertEquals("CPF", describePixKey("349.999.900-59"))
        assertEquals("CPF", describePixKey("52998224725"))
    }

    @Test
    fun `numeric and alphanumeric cnpj with or without mask is described as cnpj`() {
        assertEquals("CNPJ", describePixKey("11222333000181"))
        assertEquals("CNPJ", describePixKey("12ABC34501DE35"))
        assertEquals("CNPJ", describePixKey("12abc34501de35"))
        assertEquals("CNPJ", describePixKey("11.222.333/0001-81"))
        assertEquals("CNPJ", describePixKey("12.abc.345/01de-35"))
    }

    @Test
    fun `fourteen character string with punctuation or accent is not described as cnpj`() {
        assertEquals(14, "(34)99999-1234".length)
        assertEquals("Chave", describePixKey("(34)99999-1234"))
        assertEquals(14, "chave-14-chars".length)
        assertEquals("Chave", describePixKey("chave-14-chars"))
        assertEquals(14, "1234567890123ç".length)
        assertEquals("Chave", describePixKey("1234567890123ç"))
    }

    @Test
    fun `uuid is described as random key regardless of case`() {
        assertEquals("Chave aleatória", describePixKey("550e8400-e29b-41d4-a716-446655440000"))
        assertEquals("Chave aleatória", describePixKey("550E8400-E29B-41D4-A716-446655440000"))
    }

    @Test
    fun `email is described as email`() {
        assertEquals("E-mail", describePixKey("a@b.com"))
        assertEquals("E-mail", describePixKey("Barbearia.Silva@Exemplo.COM"))
    }

    @Test
    fun `brazilian cellphone and foreign phone are described distinctly`() {
        assertEquals("Celular", describePixKey("+5534999991234"))
        assertEquals("Celular", describePixKey("+5511987654321"))
        assertEquals("telefone de outro país", describePixKey("+5434999991234"))
        assertEquals("telefone de outro país", describePixKey("+351912345678"))
        assertEquals("telefone de outro país", describePixKey("+15551234567"))
    }

    @Test
    fun `unrecognized key falls back to generic label`() {
        assertEquals("Chave", describePixKey(""))
        assertEquals("Chave", describePixKey("chave-pix-invalida"))
    }
}
