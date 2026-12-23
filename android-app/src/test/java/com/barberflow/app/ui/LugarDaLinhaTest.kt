package com.barberflow.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LugarDaLinhaTest {
    @Test
    fun `first composition is free and repeated taps on a still row keep working`() {
        var agora = 1_000L
        val lugar = LugarDaLinha(indiceInicial = 1, agoraMs = { agora })
        var toques = 0

        assertTrue(lugar.podeTocar())
        lugar.aoTocar { toques++ }
        lugar.atualizar(1)
        lugar.aoTocar { toques++ }

        assertEquals(2, toques)
    }

    @Test
    fun `moving row ignores taps under 500 ms and accepts from 500 ms on`() {
        var agora = 1_000L
        val lugar = LugarDaLinha(indiceInicial = 1, agoraMs = { agora })
        var toques = 0

        lugar.atualizar(0)
        assertFalse(lugar.podeTocar())
        lugar.aoTocar { toques++ }

        agora = 1_499L
        assertFalse(lugar.podeTocar())
        lugar.aoTocar { toques++ }
        assertEquals(0, toques)

        agora = 1_500L
        assertTrue(lugar.podeTocar())
        lugar.aoTocar { toques++ }
        assertEquals(1, toques)
    }

    @Test
    fun `a second move restarts the cooldown even starting from zero`() {
        var agora = 0L
        val lugar = LugarDaLinha(indiceInicial = 2, agoraMs = { agora })

        assertTrue(lugar.podeTocar())
        lugar.atualizar(1)
        assertFalse(lugar.podeTocar())

        agora = 500L
        assertTrue(lugar.podeTocar())

        lugar.atualizar(0)
        assertFalse(lugar.podeTocar())

        agora = 999L
        assertFalse(lugar.podeTocar())

        agora = 1_000L
        assertTrue(lugar.podeTocar())
    }
}
