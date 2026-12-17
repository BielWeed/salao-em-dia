package com.barberflow.app.instalacao

import com.barberflow.app.messaging.isAndroidSupportedForRobot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoboGuiaLogicTest {

    @Test
    fun `covers all 8 boolean combinations for current step visual states and readiness`() {
        // 1. (F, F, F) -> passo 1 atual, 2 e 3 futuros
        val fff = calcularProgressoRoboGuia(EstadoRoboGuia(termo = false, notificacoes = false, servico = false, pausado = false))
        assertEquals(1, fff.passoAtual)
        assertEquals(listOf(EstadoPasso.ATUAL, EstadoPasso.FUTURO, EstadoPasso.FUTURO), fff.estados)
        assertFalse(fff.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.EM_ANDAMENTO, fff.estadoFinal)
        assertFalse(fff.tudoPronto)

        // 2. (F, F, T) -> sem notificações, serviço não conta como feito nem atual; passo 1 atual
        val fft = calcularProgressoRoboGuia(EstadoRoboGuia(termo = false, notificacoes = false, servico = true, pausado = false))
        assertEquals(1, fft.passoAtual)
        assertEquals(listOf(EstadoPasso.ATUAL, EstadoPasso.FUTURO, EstadoPasso.FUTURO), fft.estados)
        assertFalse(fft.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.EM_ANDAMENTO, fft.estadoFinal)
        assertFalse(fft.tudoPronto)

        // 3. (F, T, F) -> notificações liberadas mas termo não aceito: passo 1 atual e passo 2 aparece como FEITO
        val ftf = calcularProgressoRoboGuia(EstadoRoboGuia(termo = false, notificacoes = true, servico = false, pausado = false))
        assertEquals(1, ftf.passoAtual)
        assertEquals(listOf(EstadoPasso.ATUAL, EstadoPasso.FEITO, EstadoPasso.FUTURO), ftf.estados)
        assertFalse(ftf.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.EM_ANDAMENTO, ftf.estadoFinal)
        assertFalse(ftf.tudoPronto)

        // 4. (F, T, T) -> notificações e serviço ok mas termo não aceito: passo 1 atual, 2 e 3 feitos
        val ftt = calcularProgressoRoboGuia(EstadoRoboGuia(termo = false, notificacoes = true, servico = true, pausado = false))
        assertEquals(1, ftt.passoAtual)
        assertEquals(listOf(EstadoPasso.ATUAL, EstadoPasso.FEITO, EstadoPasso.FEITO), ftt.estados)
        assertFalse(ftt.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.EM_ANDAMENTO, ftt.estadoFinal)
        assertFalse(ftt.tudoPronto)

        // 5. (T, F, F) -> termo aceito, falta notificação: passo 2 atual
        val tff = calcularProgressoRoboGuia(EstadoRoboGuia(termo = true, notificacoes = false, servico = false, pausado = false))
        assertEquals(2, tff.passoAtual)
        assertEquals(listOf(EstadoPasso.FEITO, EstadoPasso.ATUAL, EstadoPasso.FUTURO), tff.estados)
        assertFalse(tff.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.EM_ANDAMENTO, tff.estadoFinal)
        assertFalse(tff.tudoPronto)

        // 6. (T, F, T) -> passo 3 nunca pode ser atual nem feito enquanto o passo 2 não estiver feito
        val tft = calcularProgressoRoboGuia(EstadoRoboGuia(termo = true, notificacoes = false, servico = true, pausado = false))
        assertEquals(2, tft.passoAtual)
        assertEquals(listOf(EstadoPasso.FEITO, EstadoPasso.ATUAL, EstadoPasso.FUTURO), tft.estados)
        assertFalse(tft.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.EM_ANDAMENTO, tft.estadoFinal)
        assertFalse(tft.tudoPronto)

        // 7. (T, T, F) -> termo e notificações feitos, aguardando serviço: passo 3 atual
        val ttf = calcularProgressoRoboGuia(EstadoRoboGuia(termo = true, notificacoes = true, servico = false, pausado = false))
        assertEquals(3, ttf.passoAtual)
        assertEquals(listOf(EstadoPasso.FEITO, EstadoPasso.FEITO, EstadoPasso.ATUAL), ttf.estados)
        assertFalse(ttf.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.EM_ANDAMENTO, ttf.estadoFinal)
        assertFalse(ttf.tudoPronto)

        // 8. (T, T, T) com robô ligado e licença ativa -> respondendo (tudoPronto == true)
        val tttLigado = calcularProgressoRoboGuia(
            EstadoRoboGuia(termo = true, notificacoes = true, servico = true, pausado = false, licencaAtiva = true),
        )
        assertNull(tttLigado.passoAtual)
        assertEquals(listOf(EstadoPasso.FEITO, EstadoPasso.FEITO, EstadoPasso.FEITO), tttLigado.estados)
        assertTrue(tttLigado.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.RESPONDENDO, tttLigado.estadoFinal)
        assertTrue(tttLigado.tudoPronto)
    }

    @Test
    fun `final state distinguishes paused unactivated checking and responding when all 3 steps are done`() {
        val pausado = calcularProgressoRoboGuia(
            EstadoRoboGuia(termo = true, notificacoes = true, servico = true, pausado = true, licencaAtiva = true),
        )
        assertNull(pausado.passoAtual)
        assertTrue(pausado.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.PRONTO_PARA_LIGAR, pausado.estadoFinal)
        assertFalse(pausado.tudoPronto)

        val semLicencaPausado = calcularProgressoRoboGuia(
            EstadoRoboGuia(termo = true, notificacoes = true, servico = true, pausado = true, licencaAtiva = false),
        )
        assertTrue(semLicencaPausado.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.PRECISA_ATIVACAO, semLicencaPausado.estadoFinal)
        assertFalse(semLicencaPausado.tudoPronto)

        val semLicencaDespausado = calcularProgressoRoboGuia(
            EstadoRoboGuia(termo = true, notificacoes = true, servico = true, pausado = false, licencaAtiva = false),
        )
        assertTrue(semLicencaDespausado.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.PRECISA_ATIVACAO, semLicencaDespausado.estadoFinal)
        assertFalse(semLicencaDespausado.tudoPronto)

        val conferindoLicenca = calcularProgressoRoboGuia(
            EstadoRoboGuia(termo = true, notificacoes = true, servico = true, pausado = false, licencaAtiva = null),
        )
        assertTrue(conferindoLicenca.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.CONFERINDO_ATIVACAO, conferindoLicenca.estadoFinal)
        assertFalse(conferindoLicenca.tudoPronto)

        val respondendo = calcularProgressoRoboGuia(
            EstadoRoboGuia(termo = true, notificacoes = true, servico = true, pausado = false, licencaAtiva = true),
        )
        assertTrue(respondendo.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.RESPONDENDO, respondendo.estadoFinal)
        assertTrue(respondendo.tudoPronto)
    }

    @Test
    fun `podeLigarRobo and motivoNaoPodeLigarRobo cover all prerequisite combinations`() {
        assertTrue(podeLigarRobo(termoAceito = true, notificacoesLiberadas = true, licencaAtiva = true))
        assertNull(motivoNaoPodeLigarRobo(termoAceito = true, notificacoesLiberadas = true, licencaAtiva = true))

        // Só falta licença -> FALTA_ATIVACAO
        assertFalse(podeLigarRobo(termoAceito = true, notificacoesLiberadas = true, licencaAtiva = false))
        assertEquals(
            MotivoNaoPodeLigarRobo.FALTA_ATIVACAO,
            motivoNaoPodeLigarRobo(termoAceito = true, notificacoesLiberadas = true, licencaAtiva = false),
        )

        // Falta termo ou notificações (com ou sem licença) -> FALTA_PASSO_A_PASSO
        val faltandoPasso = listOf(
            Triple(false, false, false),
            Triple(false, false, true),
            Triple(false, true, false),
            Triple(false, true, true),
            Triple(true, false, false),
            Triple(true, false, true),
        )
        for ((termo, notif, licenca) in faltandoPasso) {
            assertFalse(podeLigarRobo(termoAceito = termo, notificacoesLiberadas = notif, licencaAtiva = licenca))
            assertEquals(
                MotivoNaoPodeLigarRobo.FALTA_PASSO_A_PASSO,
                motivoNaoPodeLigarRobo(termoAceito = termo, notificacoesLiberadas = notif, licencaAtiva = licenca),
            )
        }
    }

    @Test
    fun `individual step properties match estados list`() {
        val progresso = calcularProgressoRoboGuia(EstadoRoboGuia(termo = false, notificacoes = true, servico = false))
        assertEquals(EstadoPasso.ATUAL, progresso.passo1)
        assertEquals(EstadoPasso.FEITO, progresso.passo2)
        assertEquals(EstadoPasso.FUTURO, progresso.passo3)
        assertEquals(listOf(progresso.passo1, progresso.passo2, progresso.passo3), progresso.estados)
    }

    @Test
    fun `missing WhatsApp Business prevents RESPONDENDO and blocks podeLigarRobo`() {
        val semBusinessDespausado = calcularProgressoRoboGuia(
            EstadoRoboGuia(
                termo = true,
                notificacoes = true,
                servico = true,
                pausado = false,
                licencaAtiva = true,
                whatsappBusinessInstalado = false,
            ),
        )
        assertTrue(semBusinessDespausado.passosConcluidos)
        assertEquals(EstadoFinalRoboGuia.PRECISA_WHATSAPP_BUSINESS, semBusinessDespausado.estadoFinal)
        assertFalse(semBusinessDespausado.tudoPronto)

        val semBusinessPausado = calcularProgressoRoboGuia(
            EstadoRoboGuia(
                termo = true,
                notificacoes = true,
                servico = true,
                pausado = true,
                licencaAtiva = true,
                whatsappBusinessInstalado = false,
            ),
        )
        assertEquals(EstadoFinalRoboGuia.PRECISA_WHATSAPP_BUSINESS, semBusinessPausado.estadoFinal)
        assertFalse(semBusinessPausado.tudoPronto)

        // Sem licença ainda pede ativação primeiro antes do WhatsApp Business.
        val semLicencaNemBusiness = calcularProgressoRoboGuia(
            EstadoRoboGuia(
                termo = true,
                notificacoes = true,
                servico = true,
                pausado = false,
                licencaAtiva = false,
                whatsappBusinessInstalado = false,
            ),
        )
        assertEquals(EstadoFinalRoboGuia.PRECISA_ATIVACAO, semLicencaNemBusiness.estadoFinal)
        assertFalse(semLicencaNemBusiness.tudoPronto)

        assertFalse(
            podeLigarRobo(
                termoAceito = true,
                notificacoesLiberadas = true,
                licencaAtiva = true,
                whatsappBusinessInstalado = false,
            ),
        )
        assertEquals(
            MotivoNaoPodeLigarRobo.FALTA_WHATSAPP_BUSINESS,
            motivoNaoPodeLigarRobo(
                termoAceito = true,
                notificacoesLiberadas = true,
                licencaAtiva = true,
                whatsappBusinessInstalado = false,
            ),
        )
    }

    @Test
    fun `unsupported android below api 28 prevents RESPONDENDO never marks steps done and blocks podeLigarRobo`() {
        for (sdk in listOf(26, 27)) {
            val suportado = isAndroidSupportedForRobot(sdk)
            assertFalse(suportado)

            for (pausado in listOf(false, true)) {
                val progresso = calcularProgressoRoboGuia(
                    EstadoRoboGuia(
                        termo = true,
                        notificacoes = true,
                        servico = true,
                        pausado = pausado,
                        licencaAtiva = true,
                        whatsappBusinessInstalado = true,
                        androidSuportado = suportado,
                    ),
                )
                assertEquals(EstadoFinalRoboGuia.ANDROID_NAO_SUPORTADO, progresso.estadoFinal)
                assertFalse(progresso.tudoPronto)
                assertFalse(progresso.passosConcluidos)
                assertNull(progresso.passoAtual)
                assertEquals(
                    listOf(EstadoPasso.FUTURO, EstadoPasso.FUTURO, EstadoPasso.FUTURO),
                    progresso.estados,
                )
            }

            assertFalse(
                podeLigarRobo(
                    termoAceito = true,
                    notificacoesLiberadas = true,
                    licencaAtiva = true,
                    whatsappBusinessInstalado = true,
                    androidSuportado = suportado,
                ),
            )
            assertEquals(
                MotivoNaoPodeLigarRobo.ANDROID_NAO_SUPORTADO,
                motivoNaoPodeLigarRobo(
                    termoAceito = true,
                    notificacoesLiberadas = true,
                    licencaAtiva = true,
                    whatsappBusinessInstalado = true,
                    androidSuportado = suportado,
                ),
            )
        }

        val suportado28 = isAndroidSupportedForRobot(28)
        assertTrue(suportado28)
        assertTrue(
            podeLigarRobo(
                termoAceito = true,
                notificacoesLiberadas = true,
                licencaAtiva = true,
                whatsappBusinessInstalado = true,
                androidSuportado = suportado28,
            ),
        )
        assertNull(
            motivoNaoPodeLigarRobo(
                termoAceito = true,
                notificacoesLiberadas = true,
                licencaAtiva = true,
                whatsappBusinessInstalado = true,
                androidSuportado = suportado28,
            ),
        )
    }
}
