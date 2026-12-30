package com.barberflow.app.conversation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Procurar é flexível; decidir é exato: só o "sim" claro, com a mensagem inteira. */
class ClearYesTest {
    private val yes = listOf(
        "sim", "Sim!", "SIM", "ok", "Ok.", "*sim*", "confirmar", "confirma", "confirmo", "confirmado", "pode", "pode seguir",
        "pode confirmar", "isso", "certo", "beleza", "fechado", "👍", "👍🏽", "ok 👍", "confima", "comfirma", "sim, por favor",
        "Por favor, confirma", "sim, pode confirmar",
    )
    private val notYes = listOf(
        "", "?", "sim?", "pode ser", "acho que sim", "ok, mas...", "ok mas troca", "sim, só troca a cerveja", "confirma o endereço?",
        "não confirma", "nao", "não", "sin", "simm", "talvez", "ok 2", "sim 1", "👎", "👍👎", "😂", "certo?", "confirmação", "isso não",
        "por favor", "beleza?", "sim não",
    )

    @Test
    fun `only the whole message being a clear yes counts`() {
        for (text in yes) assertTrue("\"$text\" devia confirmar", isClearYes(text))
        for (text in notYes) assertFalse("\"$text\" não pode confirmar", isClearYes(text))
    }
}
