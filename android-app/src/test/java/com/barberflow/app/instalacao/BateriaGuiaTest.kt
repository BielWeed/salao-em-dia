package com.barberflow.app.instalacao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BateriaGuiaTest {

    @Test
    fun `marcaDe classifies xiaomi redmi poco samsung and other manufacturers`() {
        assertEquals(Marca.XIAOMI, marcaDe("Xiaomi"))
        assertEquals(Marca.XIAOMI, marcaDe("XIAOMI"))
        assertEquals(Marca.XIAOMI, marcaDe("Redmi"))
        assertEquals(Marca.XIAOMI, marcaDe("POCO"))
        assertEquals(Marca.SAMSUNG, marcaDe("samsung"))
        assertEquals(Marca.SAMSUNG, marcaDe("SAMSUNG"))
        assertEquals(Marca.OUTRA, marcaDe("motorola"))
        assertEquals(Marca.OUTRA, marcaDe(""))
        assertEquals(Marca.OUTRA, marcaDe("   "))
    }

    @Test
    fun `nomeDaMarca formats chip label for known and unknown manufacturers`() {
        assertEquals("Motorola", nomeDaMarca("motorola"))
        assertEquals("Motorola", nomeDaMarca("MOTOROLA"))
        assertEquals("Celular", nomeDaMarca(""))
        assertEquals("Celular", nomeDaMarca("   "))
        assertEquals("Xiaomi", nomeDaMarca("Xiaomi"))
        assertEquals("Xiaomi", nomeDaMarca("XIAOMI"))
        assertEquals("Xiaomi", nomeDaMarca("Redmi"))
        assertEquals("Xiaomi", nomeDaMarca("POCO"))
        assertEquals("Samsung", nomeDaMarca("samsung"))
        assertEquals("Samsung", nomeDaMarca("SAMSUNG"))
        assertEquals("OnePlus", nomeDaMarca("OnePlus"))
    }

    @Test
    fun `passoAtual covers all 8 boolean combinations in order 1 to 3`() {
        assertEquals(1, passoAtual(EstadoGuia(bateriaLivre = false, passo2 = false, passo3 = false)))
        assertEquals(1, passoAtual(EstadoGuia(bateriaLivre = false, passo2 = false, passo3 = true)))
        assertEquals(1, passoAtual(EstadoGuia(bateriaLivre = false, passo2 = true, passo3 = false)))
        assertEquals(1, passoAtual(EstadoGuia(bateriaLivre = false, passo2 = true, passo3 = true)))
        assertEquals(2, passoAtual(EstadoGuia(bateriaLivre = true, passo2 = false, passo3 = false)))
        assertEquals(2, passoAtual(EstadoGuia(bateriaLivre = true, passo2 = false, passo3 = true)))
        assertEquals(3, passoAtual(EstadoGuia(bateriaLivre = true, passo2 = true, passo3 = false)))
        assertNull(passoAtual(EstadoGuia(bateriaLivre = true, passo2 = true, passo3 = true)))
    }

    @Test
    fun `passoAtual treats null bateriaLivre as pending`() {
        assertEquals(1, passoAtual(EstadoGuia(bateriaLivre = null, passo2 = false, passo3 = false)))
        assertEquals(1, passoAtual(EstadoGuia(bateriaLivre = null, passo2 = false, passo3 = true)))
        assertEquals(1, passoAtual(EstadoGuia(bateriaLivre = null, passo2 = true, passo3 = false)))
        assertEquals(1, passoAtual(EstadoGuia(bateriaLivre = null, passo2 = true, passo3 = true)))
    }

    @Test
    fun `textosDoPasso2 returns brand specific title and explanation`() {
        assertEquals(
            "Deixar iniciar sozinho" to "Na tela que abrir, ligue o Salão em Dia.",
            textosDoPasso2(Marca.XIAOMI),
        )
        assertEquals(
            "Tirar da lista de apps em suspensão" to "Em Bateria, deixe o Salão em Dia como Sem restrições.",
            textosDoPasso2(Marca.SAMSUNG),
        )
        assertEquals(
            "Deixar rodar em segundo plano" to "Em Bateria, escolha Sem restrições para o Salão em Dia.",
            textosDoPasso2(Marca.OUTRA),
        )
    }
}
