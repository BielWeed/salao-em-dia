package com.barberflow.app.contatos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContatosSearchFiller05117Test {
    private val fillerPhoneQueries = listOf(
        "\u3164998771203",
        "\u115F34998771203",
        "\uFFA0998771203",
        "\u1160998771203",
    )

    private fun contato(id: Long, chave: String, nome: String, telefone: String): ContatoCelular =
        ContatoCelular(id, chave, nome, listOf(NumeroContato(telefone, null, 2, null)))

    @Test
    fun `buscarContatos and IndiceBuscaContatos ignore Lo fillers in phone queries`() {
        val contatos = listOf(
            contato(1L, "k-maria", "Maria Silva", "(34) 99877-1203"),
            contato(2L, "k-joao", "João Pedro", "(34) 99123-4567"),
        )
        val lista = reconhecerContatos(contatos, emptyList(), emptyList(), truncado = false)
        val indice = IndiceBuscaContatos(lista)

        for (query in fillerPhoneQueries) {
            assertEquals(query, listOf("k-maria"), buscarContatos(lista, query).map { it.chave })
            assertEquals(query, listOf("k-maria"), indice.buscar(query).map { it.chave })
        }

        // Controle negativo: letra real + filler ou filler isolado nao viram busca numerica.
        assertTrue(buscarContatos(lista, "Maria\u3164").isEmpty())
        assertTrue(indice.buscar("Maria\u3164").isEmpty())
        assertTrue(buscarContatos(lista, "Maria\u3164998771203").isEmpty())
        assertTrue(indice.buscar("Maria\u3164998771203").isEmpty())
        assertTrue(buscarContatos(lista, "\u3164").isEmpty())
        assertTrue(indice.buscar("\u3164").isEmpty())

        assertEquals(listOf("k-joao"), buscarContatos(lista, "João").map { it.chave })
        assertEquals(listOf("k-joao"), indice.buscar("João").map { it.chave })

        val comLiteral = reconhecerContatos(
            contatos + contato(3L, "k-maria-filler", "Maria\u3164", "(34) 99000-1111"),
            emptyList(),
            emptyList(),
            truncado = false,
        )
        val indiceComLiteral = IndiceBuscaContatos(comLiteral)
        val esperado = listOf("k-maria-filler")
        assertEquals(esperado, buscarContatos(comLiteral, "Maria\u3164").map { it.chave })
        assertEquals(esperado, indiceComLiteral.buscar("Maria\u3164").map { it.chave })
    }
}
