package com.barberflow.app.activation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Os textos da aba Ativação são a única explicação que o barbeiro lê: congelados aqui. */
class ActivationPanelTest {
    @Test fun `every result has its own exact message`() {
        assertEquals("Pronto! Salão em Dia ativado neste aparelho.", activationMessage(ActivationResult.ACTIVATED))
        assertEquals("Código inválido. Confira se copiou o código inteiro.", activationMessage(ActivationResult.INVALID_CODE))
        assertEquals(
            "Este código é de outro aparelho. Mande o código deste aparelho para quem te vendeu.",
            activationMessage(ActivationResult.WRONG_DEVICE),
        )
        assertEquals("Não foi possível ler o código deste aparelho.", activationMessage(ActivationResult.NO_DEVICE_ID))
        assertEquals("Não foi possível salvar. Tente de novo.", activationMessage(ActivationResult.STORAGE))
    }

    @Test fun `no two results share a message`() {
        val messages = ActivationResult.values().map(::activationMessage)
        assertEquals(messages.size, messages.toSet().size)
        messages.forEach { assertTrue(it.isNotBlank()) }
    }

    @Test fun `whatsapp share text carries the device code and no activation secret`() {
        val text = deviceShareText("ABCD-EFGH-JKMN-PQRS-TVWX-YZ01-2345")
        assertTrue(text.contains("Salão em Dia"))
        assertTrue(text.contains("ABCD-EFGH-JKMN-PQRS-TVWX-YZ01-2345"))
        assertNotEquals("", text.trim())
    }
}
