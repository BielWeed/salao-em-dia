package com.barberflow.app

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Flags de distribuição conferidas contra a distribuição que o Gradle compilou (`-Pdistribuicao`, padrão `apk`).
 * O Gradle passa o valor por `salaoemdia.distribuicao`: assim o teste do APK nunca aceita flags da Play nem o
 * contrário, e a mesma classe roda nas duas chamadas.
 */
class DistributionFlagsTest {
    private val distribuicao: String = System.getProperty("salaoemdia.distribuicao")
        ?: error("o Gradle deve passar -Dsalaoemdia.distribuicao aos testes")

    @Test
    fun `compiled flags match the distribution gradle built`() {
        val apk = when (distribuicao) {
            "apk" -> true
            "play" -> false
            else -> error("distribuição desconhecida: $distribuicao")
        }
        assertEquals("PLAY_DISTRIBUTION ($distribuicao)", !apk, BuildConfig.PLAY_DISTRIBUTION)
        assertEquals("SELF_UPDATE_ENABLED ($distribuicao)", apk, BuildConfig.SELF_UPDATE_ENABLED)
        assertEquals("DIRECT_BATTERY_EXEMPTION ($distribuicao)", apk, BuildConfig.DIRECT_BATTERY_EXEMPTION)
        assertEquals("KEEP_ALIVE_FGS ($distribuicao)", apk, BuildConfig.KEEP_ALIVE_FGS)
    }
}
