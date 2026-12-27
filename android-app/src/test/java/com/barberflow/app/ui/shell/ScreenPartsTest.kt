package com.barberflow.app.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.Locale

/** Formatação de texto do cabeçalho das abas independente do idioma do celular. */
class ScreenPartsTest {
    @Test
    fun `formatTabOverline uses pt-BR uppercase without Turkish dotted I`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val texto = formatTabOverline("Clientes")
            assertEquals("CLIENTES", texto)
            assertFalse(texto.contains('\u0130'))
        } finally {
            Locale.setDefault(previous)
        }
    }
}
