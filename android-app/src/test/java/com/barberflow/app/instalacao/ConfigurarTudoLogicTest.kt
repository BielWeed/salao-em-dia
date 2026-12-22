package com.barberflow.app.instalacao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConfigurarTudoLogicTest {

    @Test
    fun `etapasPendentes covers all combinations in strict order ATIVACAO then ROBO then BATERIA`() {
        assertEquals(
            listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.ROBO, EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = false, roboPronto = false, bateriaLivre = false),
        )
        assertEquals(
            listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.ROBO, EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = false, roboPronto = false, bateriaLivre = null),
        )
        assertEquals(
            listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.ROBO),
            etapasPendentes(licensed = false, roboPronto = false, bateriaLivre = true),
        )
        assertEquals(
            listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = false, roboPronto = true, bateriaLivre = false),
        )
        assertEquals(
            listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = false, roboPronto = true, bateriaLivre = null),
        )
        assertEquals(
            listOf(EtapaInstalacao.ATIVACAO),
            etapasPendentes(licensed = false, roboPronto = true, bateriaLivre = true),
        )
        assertEquals(
            listOf(EtapaInstalacao.ROBO, EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = true, roboPronto = false, bateriaLivre = false),
        )
        assertEquals(
            listOf(EtapaInstalacao.ROBO, EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = true, roboPronto = false, bateriaLivre = null),
        )
        assertEquals(
            listOf(EtapaInstalacao.ROBO),
            etapasPendentes(licensed = true, roboPronto = false, bateriaLivre = true),
        )
        assertEquals(
            listOf(EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = true, roboPronto = true, bateriaLivre = false),
        )
        assertEquals(
            listOf(EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = true, roboPronto = true, bateriaLivre = null),
        )
        assertEquals(
            emptyList<EtapaInstalacao>(),
            etapasPendentes(licensed = true, roboPronto = true, bateriaLivre = true),
        )
    }

    @Test
    fun `etapasPendentes omits ROBO on unsupported android while keeping ATIVACAO and BATERIA`() {
        assertEquals(
            listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = false, roboPronto = false, bateriaLivre = false, androidSuportado = false),
        )
        assertEquals(
            listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = false, roboPronto = false, bateriaLivre = null, androidSuportado = false),
        )
        assertEquals(
            listOf(EtapaInstalacao.ATIVACAO),
            etapasPendentes(licensed = false, roboPronto = false, bateriaLivre = true, androidSuportado = false),
        )
        assertEquals(
            listOf(EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = true, roboPronto = false, bateriaLivre = false, androidSuportado = false),
        )
        assertEquals(
            listOf(EtapaInstalacao.BATERIA),
            etapasPendentes(licensed = true, roboPronto = false, bateriaLivre = null, androidSuportado = false),
        )
        assertEquals(
            emptyList<EtapaInstalacao>(),
            etapasPendentes(licensed = true, roboPronto = false, bateriaLivre = true, androidSuportado = false),
        )
        assertEquals(
            emptyList<EtapaInstalacao>(),
            etapasPendentes(licensed = true, roboPronto = true, bateriaLivre = true, androidSuportado = false),
        )
        assertEquals(
            listOf(EtapaInstalacao.ROBO),
            etapasPendentes(licensed = true, roboPronto = false, bateriaLivre = true, androidSuportado = true),
        )
    }

    @Test
    fun `proximaEtapa picks first pending step different from atual`() {
        val todas = listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.ROBO, EtapaInstalacao.BATERIA)
        assertEquals(EtapaInstalacao.ATIVACAO, proximaEtapa(todas, atual = null))
        assertEquals(EtapaInstalacao.ROBO, proximaEtapa(todas, atual = EtapaInstalacao.ATIVACAO))
        assertEquals(EtapaInstalacao.ATIVACAO, proximaEtapa(todas, atual = EtapaInstalacao.ROBO))
        assertEquals(EtapaInstalacao.ATIVACAO, proximaEtapa(todas, atual = EtapaInstalacao.BATERIA))

        val roboEBateria = listOf(EtapaInstalacao.ROBO, EtapaInstalacao.BATERIA)
        assertEquals(EtapaInstalacao.ROBO, proximaEtapa(roboEBateria, atual = EtapaInstalacao.ATIVACAO))
        assertEquals(EtapaInstalacao.BATERIA, proximaEtapa(roboEBateria, atual = EtapaInstalacao.ROBO))
        assertEquals(EtapaInstalacao.ROBO, proximaEtapa(roboEBateria, atual = EtapaInstalacao.BATERIA))

        val soBateria = listOf(EtapaInstalacao.BATERIA)
        assertEquals(EtapaInstalacao.BATERIA, proximaEtapa(soBateria, atual = EtapaInstalacao.ATIVACAO))
        assertEquals(EtapaInstalacao.BATERIA, proximaEtapa(soBateria, atual = EtapaInstalacao.ROBO))
        assertNull(proximaEtapa(soBateria, atual = EtapaInstalacao.BATERIA))

        assertNull(proximaEtapa(emptyList(), atual = null))
        assertNull(proximaEtapa(emptyList(), atual = EtapaInstalacao.ATIVACAO))
        assertNull(proximaEtapa(emptyList(), atual = EtapaInstalacao.ROBO))
        assertNull(proximaEtapa(emptyList(), atual = EtapaInstalacao.BATERIA))
    }

    @Test
    fun `rotuloBotao shows Configurar tudo when none done and remaining count when partially done`() {
        assertEquals("Configurar tudo", rotuloBotao(3))
        assertEquals("Configurar tudo", rotuloBotao(3, total = 3))
        assertEquals("Continuar configuração · faltam 2", rotuloBotao(2))
        assertEquals("Continuar configuração · falta 1", rotuloBotao(1))
        assertEquals("", rotuloBotao(0))
        assertEquals("", rotuloBotao(-1))

        assertEquals(
            "Configurar tudo",
            rotuloBotao(listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.ROBO, EtapaInstalacao.BATERIA)),
        )
        assertEquals(
            "Continuar configuração · faltam 2",
            rotuloBotao(listOf(EtapaInstalacao.ROBO, EtapaInstalacao.BATERIA)),
        )
        assertEquals(
            "Continuar configuração · falta 1",
            rotuloBotao(listOf(EtapaInstalacao.BATERIA)),
        )
        assertEquals("", rotuloBotao(emptyList()))
    }

    @Test
    fun `rotuloBotaoFinal names each next step or falls back to Voltar para a Instalacao`() {
        assertEquals("Próximo passo: ativar o aparelho", rotuloBotaoFinal(EtapaInstalacao.ATIVACAO))
        assertEquals("Próximo passo: ligar o robô", rotuloBotaoFinal(EtapaInstalacao.ROBO))
        assertEquals("Próximo passo: liberar a bateria", rotuloBotaoFinal(EtapaInstalacao.BATERIA))
        assertEquals("Voltar para a Instalação", rotuloBotaoFinal(null))
    }
}
