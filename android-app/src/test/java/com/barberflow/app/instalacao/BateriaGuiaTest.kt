package com.barberflow.app.instalacao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
            "Deixar iniciar sozinho" to "Ligue o Salão em Dia nesta tela. Depois, em Informações do app > Economia de bateria, escolha Sem restrições.",
            textosDoPasso2(Marca.XIAOMI),
        )
        assertEquals(
            "Tirar da lista de apps em suspensão" to "Adicione o Salão em Dia na lista de apps que nunca entram em suspensão.",
            textosDoPasso2(Marca.SAMSUNG),
        )
        assertEquals(
            "Deixar rodar em segundo plano" to "Em Bateria, escolha Sem restrições para o Salão em Dia.",
            textosDoPasso2(Marca.OUTRA),
        )
    }

    @Test
    fun `xiaomi step 2 asks for both autostart and unrestricted battery saver on every screen variant`() {
        val expectedAutostart =
            "Deixar iniciar sozinho" to "Ligue o Salão em Dia nesta tela. Depois, em Informações do app > Economia de bateria, escolha Sem restrições."
        val expectedFallback =
            "Deixar iniciar sozinho" to "Ligue Início automático e, em Economia de bateria, escolha Sem restrições para o Salão em Dia."

        assertEquals(expectedAutostart, textosDoPasso2(Marca.XIAOMI, telaAberta = null))
        assertEquals(expectedAutostart, textosDoPasso2(Marca.XIAOMI, TelaAjustePasso2.AUTOSTART))
        assertEquals(expectedFallback, textosDoPasso2(Marca.XIAOMI, TelaAjustePasso2.INFORMACOES_APP))
        assertEquals(expectedFallback, textosDoPasso2(Marca.XIAOMI, TelaAjustePasso2.NENHUMA))
    }

    @Test
    fun `xiaomi step 2 reports opened screen and adapts explanation when fallback opens app details`() {
        assertEquals(
            listOf(TelaAjustePasso2.AUTOSTART, TelaAjustePasso2.INFORMACOES_APP),
            telasCandidatasPasso2(Marca.XIAOMI),
        )
        assertEquals(
            listOf(TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER, TelaAjustePasso2.INFORMACOES_APP),
            telasCandidatasPasso2(Marca.SAMSUNG),
        )
        assertEquals(listOf(TelaAjustePasso2.INFORMACOES_APP), telasCandidatasPasso2(Marca.OUTRA))

        val abriuAutostart = escolherTelaPasso2(Marca.XIAOMI) { it == TelaAjustePasso2.AUTOSTART }
        assertEquals(TelaAjustePasso2.AUTOSTART, abriuAutostart)
        assertEquals(
            "Deixar iniciar sozinho" to "Ligue o Salão em Dia nesta tela. Depois, em Informações do app > Economia de bateria, escolha Sem restrições.",
            textosDoPasso2(Marca.XIAOMI, abriuAutostart),
        )

        val abriuPlanoB = escolherTelaPasso2(Marca.XIAOMI) { it == TelaAjustePasso2.INFORMACOES_APP }
        assertEquals(TelaAjustePasso2.INFORMACOES_APP, abriuPlanoB)
        assertEquals(
            "Deixar iniciar sozinho" to "Ligue Início automático e, em Economia de bateria, escolha Sem restrições para o Salão em Dia.",
            textosDoPasso2(Marca.XIAOMI, abriuPlanoB),
        )

        val naoAbriuNada = escolherTelaPasso2(Marca.XIAOMI) { false }
        assertEquals(TelaAjustePasso2.NENHUMA, naoAbriuNada)
        assertEquals(
            "Deixar iniciar sozinho" to "Ligue Início automático e, em Economia de bateria, escolha Sem restrições para o Salão em Dia.",
            textosDoPasso2(Marca.XIAOMI, naoAbriuNada),
        )
    }

    @Test
    fun `samsung step 2 tries never sleeping list first and adapts explanation on fallback`() {
        val expectedDirect =
            "Tirar da lista de apps em suspensão" to "Adicione o Salão em Dia na lista de apps que nunca entram em suspensão."
        val expectedFallback =
            "Tirar da lista de apps em suspensão" to "Em Bateria, deixe o Salão em Dia como Sem restrições."

        assertEquals(
            listOf(TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER, TelaAjustePasso2.INFORMACOES_APP),
            telasCandidatasPasso2(Marca.SAMSUNG),
        )

        val abriuSamsung = escolherTelaPasso2(Marca.SAMSUNG) { it == TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER }
        assertEquals(TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER, abriuSamsung)
        assertEquals(expectedDirect, textosDoPasso2(Marca.SAMSUNG, telaAberta = null))
        assertEquals(expectedDirect, textosDoPasso2(Marca.SAMSUNG, abriuSamsung))

        val abriuPlanoB = escolherTelaPasso2(Marca.SAMSUNG) { it == TelaAjustePasso2.INFORMACOES_APP }
        assertEquals(TelaAjustePasso2.INFORMACOES_APP, abriuPlanoB)
        assertEquals(expectedFallback, textosDoPasso2(Marca.SAMSUNG, abriuPlanoB))

        val naoAbriuNada = escolherTelaPasso2(Marca.SAMSUNG) { false }
        assertEquals(TelaAjustePasso2.NENHUMA, naoAbriuNada)
        assertEquals(expectedFallback, textosDoPasso2(Marca.SAMSUNG, naoAbriuNada))

        val aposAbrirSamsung = aoTentarAbrirPasso2(EstadoPasso2(), TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER)
        assertTrue(aposAbrirSamsung.aguardandoVolta)
        assertFalse(aposAbrirSamsung.podeConfirmar)
        assertEquals(TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER, aposAbrirSamsung.telaAberta)
        assertNull(aposAbrirSamsung.erro)

        val aposVoltar = aoVoltarNoPasso2(aposAbrirSamsung)
        assertFalse(aposVoltar.aguardandoVolta)
        assertTrue(aposVoltar.podeConfirmar)
        assertEquals(TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER, aposVoltar.telaAberta)
        assertNull(aposVoltar.erro)
    }

    @Test
    fun `step 2 failure unlocks confirmation and preserves manual guidance across resume`() {
        val inicial = EstadoPasso2()
        assertFalse(inicial.podeConfirmar)
        assertFalse(inicial.aguardandoVolta)

        val aposFalha = aoTentarAbrirPasso2(inicial, TelaAjustePasso2.NENHUMA)
        assertTrue(aposFalha.podeConfirmar)
        assertFalse(aposFalha.aguardandoVolta)
        assertEquals(TelaAjustePasso2.NENHUMA, aposFalha.telaAberta)
        assertEquals(ERRO_ABRIR_AJUSTE_BATERIA, aposFalha.erro)

        // Voltar das Configurações (ON_RESUME) não pode apagar a orientação nem esconder "Já fiz".
        val aposResume = aoVoltarNoPasso2(aposFalha)
        assertTrue(aposResume.podeConfirmar)
        assertEquals(TelaAjustePasso2.NENHUMA, aposResume.telaAberta)
        assertEquals(ERRO_ABRIR_AJUSTE_BATERIA, aposResume.erro)

        // Controle: quando o atalho abre com sucesso, "Já fiz" libera no ON_RESUME e o erro fica nulo.
        val aposAbrir = aoTentarAbrirPasso2(inicial, TelaAjustePasso2.INFORMACOES_APP)
        assertTrue(aposAbrir.aguardandoVolta)
        assertFalse(aposAbrir.podeConfirmar)
        assertNull(aposAbrir.erro)
        val aposVoltarDeTelaAberta = aoVoltarNoPasso2(aposAbrir)
        assertFalse(aposVoltarDeTelaAberta.aguardandoVolta)
        assertTrue(aposVoltarDeTelaAberta.podeConfirmar)
        assertEquals(TelaAjustePasso2.INFORMACOES_APP, aposVoltarDeTelaAberta.telaAberta)
        assertNull(aposVoltarDeTelaAberta.erro)
    }
}
