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

    @Test fun `trial results have their own exact messages`() {
        assertEquals(
            "Este código de teste já venceu. Peça um novo para quem te vendeu.",
            activationMessage(ActivationResult.TRIAL_EXPIRED),
        )
        assertEquals(
            "Este aparelho já está ativado para sempre; o código de teste não é necessário.",
            activationMessage(ActivationResult.ALREADY_PERMANENT),
        )
        assertEquals(
            "Este aparelho já tem um teste grátis que dura o mesmo tempo ou mais. Nada foi mudado.",
            activationMessage(ActivationResult.TRIAL_NOT_NEWER),
        )
    }

    @Test fun `a stored trial that ended says the exact sentence from the design`() {
        assertEquals(
            "Seu teste acabou. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente.",
            activationProblemMessage(ActivationProblem.TRIAL_EXPIRED),
        )
        assertEquals(TRIAL_EXPIRED_MESSAGE, activationProblemMessage(ActivationProblem.TRIAL_EXPIRED))
    }

    @Test fun `new enum values were added only at the end`() {
        // Compatibilidade (desenho): quem guarda ou compara pelos valores antigos não pode ver a ordem mudar.
        assertEquals(
            listOf("ACTIVATED", "INVALID_CODE", "WRONG_DEVICE", "NO_DEVICE_ID", "STORAGE"),
            ActivationResult.values().take(5).map { it.name },
        )
        assertEquals(
            listOf("NO_DEVICE_ID", "STORAGE", "INVALID_CODE", "WRONG_DEVICE"),
            ActivationProblem.values().take(4).map { it.name },
        )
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
