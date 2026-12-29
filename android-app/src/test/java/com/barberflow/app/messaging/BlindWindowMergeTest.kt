package com.barberflow.app.messaging

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BlindWindowMergeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val min = 60_000L
    private val base = 1_789_560_000_000L

    @Before fun limpa() {
        limpaEstado()
    }

    @After fun limpaDepois() {
        limpaEstado()
    }

    private fun limpaEstado() {
        context.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test fun `second outage right after the first joins the windows instead of replacing`() {
        val state = RobotWatchState(context, now = { base })
        state.recordAlive(base, force = true)
        // 1ª queda: 02:00 -> 07:00
        state.onListenerConnectedHeartbeat(at = base + 300 * min)
        assertEquals(base, state.blindFrom)
        // o robô enxerga 2 min e cai de novo; volta 07:04
        state.recordAlive(base + 302 * min, force = true)
        state.onListenerConnectedHeartbeat(at = base + 304 * min)

        assertEquals("a janela continua começando na 1ª queda", base, state.blindFrom)
        assertEquals(base + 304 * min, state.blindUntil)
    }

    @Test fun `an expired window is not joined with a new outage`() {
        val state = RobotWatchState(context, now = { base })
        state.recordAlive(base, force = true)
        state.onListenerConnectedHeartbeat(at = base + 30 * min)
        // passou mais de 60 min desde o fim da 1ª janela
        state.recordAlive(base + 100 * min, force = true)
        state.onListenerConnectedHeartbeat(at = base + 110 * min)

        assertEquals(base + 100 * min, state.blindFrom)
        assertEquals(base + 110 * min, state.blindUntil)
    }
}
