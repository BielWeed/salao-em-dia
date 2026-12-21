package com.barberflow.app.messaging

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * Caca K3a (21/12/2026): na reconexao do ouvinte, o relogio do sinal de vida e a decisao "abre janela ou nao" nao podem ser
 * lidos ANTES de uma pausa terminar ou comecar no meio da gravacao.
 *
 * Antes: `paused` era lido, depois o relogio, e so entao o sinal de vida era gravado, tudo solto. Duas ordens ruins:
 *  1. `paused` lido como pausado; a pausa por limite e liberada no meio; o horario velho (dentro da pausa) era gravado por cima do
 *     sinal de vida que a liberacao puxou para o fim dela: a reconexao seguinte abria a janela de cegueira DENTRO da pausa.
 *  2. `paused` lido como livre; a dona (ou o limite) pausa no meio; a janela abria com o fim DEPOIS do inicio da pausa.
 *
 * Agora a decisao e a gravacao rodam sob a trava operacional (a mesma da pausa) e o relogio e lido dentro da trava do sinal de vida.
 *
 * Como a corrida e reproduzida sem esperar sorte: o relogio do estado de `robot_watch` e um gancho que, NA LEITURA, solta uma "outra
 * thread" (a pausa/liberacao) e espera ate 500 ms por ela. Sem trava ela termina dentro da leitura (a ordem ruim); com a trava ela
 * fica bloqueada ate a gravacao acabar (a ordem boa), e o teste a espera depois.
 */
class CacaK3aTest : BarberWaitingTestBase() {
    private val minute = 60_000L

    @Before fun clearWatchState() {
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun clearWatchStateAfter() {
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun watch() = RobotWatchState(context, now = { t })

    /** `robot_watch` cujo relogio le `t` e, UMA vez, roda [hook] logo depois de ler (o valor devolvido e o lido ANTES do gancho). */
    private fun watchWithClockHook(hook: () -> Unit): RobotWatchState {
        var pending: (() -> Unit)? = hook
        return RobotWatchState(context, now = {
            val read = t
            pending?.let { pending = null; it() }
            read
        })
    }

    private fun procBlind() = OperationalMessageProcessor(
        db, gated, { !settings.paused }, now = { t }, onDispatch = { expected = it }, settings = settings,
        replyPacing = ReplyPacing.None,
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
        blindWindow = { at -> watch().activeBlindWindow(at) },
        blindResumeAt = { at -> watch().activeBlindResumeAt(at) },
    )

    /** O cenario do K1/J3 ate 10:30, dentro da pausa por limite (10:06..10:40). Devolve o "oi" que chega as 10:20. */
    private fun pauseFrom1006To1040(): OperationalEvent {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        t = t0 - 20 * minute
        assertTrue("a hora de respostas comeca as 09:40", settings.claimOperationalReply(chat, t))
        t = t0
        watch().recordAlive(t0, force = true)
        t = t0 + 5 * minute
        assertTrue("a 1a queda abre a janela", watch().onListenerConnectedHeartbeat(at = t))
        t = t0 + 6 * minute
        settings.pauseForGlobalHourlyLimit()
        assertTrue("o limite da hora pausou o robo (10:06..10:40)", settings.paused)
        return event("k3a-m1", "oi", time = t0 + 20 * minute)
    }

    @Test fun `caca K3a - the heartbeat reads its own clock inside its lock - a release in the middle is never written over`() {
        pauseFrom1006To1040()
        val t0 = clock
        // 10:30, ja sabendo que esta pausado (openWindow = false): o relogio e lido no meio e a pausa e liberada pela outra thread.
        t = t0 + 30 * minute
        var other: Thread? = null
        val state = watchWithClockHook {
            other = Thread {
                t = t0 + 41 * minute
                check(!settings.paused) { "a pausa venceu: a leitura de `paused` a libera" }
            }.also { it.start(); it.join(500) }
        }
        state.onListenerConnectedHeartbeat(openWindow = false)
        other!!.join(5_000)

        assertFalse("a pausa foi liberada pela outra thread", settings.paused)
        assertTrue(
            "o sinal de vida nao pode ter voltado para dentro da pausa: ${watch().lastAliveAt - t0}",
            watch().lastAliveAt >= t0 + 40 * minute,
        )
    }

    @Test fun `caca K3a - the pause is released while the listener reconnects - the clock read inside the pause never lowers the signal of life`() = runBlocking {
        val m1 = pauseFrom1006To1040()
        val t0 = clock

        // 10:30: o ouvinte reconecta e le `paused` (pausado). No meio da gravacao, "outra thread" anda o relogio para 10:41 e a leitura
        // de `paused` libera a pausa vencida (sinal de vida e barreira vao para 10:40).
        t = t0 + 30 * minute
        var other: Thread? = null
        val state = watchWithClockHook {
            other = Thread {
                t = t0 + 41 * minute
                check(!settings.paused) { "a pausa venceu: a leitura de `paused` a libera" }
            }.also { it.start(); it.join(500) }
        }
        recordListenerConnected(settings, state)
        other!!.join(5_000)

        assertFalse("a pausa foi liberada pela outra thread", settings.paused)
        assertTrue(
            "o sinal de vida nao pode ter voltado para dentro da pausa: ${watch().lastAliveAt - t0}",
            watch().lastAliveAt >= t0 + 40 * minute,
        )

        // 10:42: a janela da proxima queda nasce do fim da pausa e o "oi" das 10:20 (do tempo pausado) nao e respondido.
        t = t0 + 42 * minute
        assertTrue(recordListenerConnected(settings, watch()).opened)
        procBlind().process(batch(m1), receivedAt = mapOf(m1.eventKey to t))
        assertTrue("a janela nao nasce dentro da pausa: ${watch().blindFrom - t0}", watch().blindFrom >= t0 + 40 * minute)
        assertTrue("o robo respondeu o que chegou durante a pausa por limite: ${sent()}", sent().isEmpty())
    }

    @Test fun `caca K3a - a pause starts while the listener reconnects - the blind window ends before the pause and never reaches into it`() {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        assertFalse("o robo esta solto", settings.paused)

        // 10:05: o ouvinte reconecta e le `paused` (solto). No meio da gravacao a dona toca em "Pausar" (10:03 para a outra thread; o
        // relogio volta a 10:05 em seguida, que e o que a reconexao ja leu).
        t = t0 + 5 * minute
        val pausedAt = AtomicLong(-1L)
        var other: Thread? = null
        val state = watchWithClockHook {
            t = t0 + 3 * minute
            other = Thread {
                settings.paused = true
                pausedAt.set(t)
            }.also { it.start(); it.join(500) }
            t = t0 + 5 * minute
        }
        val beat = recordListenerConnected(settings, state)
        other!!.join(5_000)

        assertTrue("a pausa da dona valeu", settings.paused)
        assertTrue("a pausa foi gravada", pausedAt.get() > 0L)
        assertTrue("a reconexao abriu a janela da queda (10:00..10:05)", beat.opened)
        assertTrue(
            "a janela de cegueira nao pode terminar depois do inicio da pausa: janela ate ${watch().blindUntil - t0}, pausa em ${pausedAt.get() - t0}",
            watch().blindUntil <= pausedAt.get(),
        )
    }

    @Test fun `caca K3a control - an ordinary reconnection records the clock it read and opens the window of the fall`() {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        t = t0 + 7 * minute
        val beat = recordListenerConnected(settings, watch())
        assertTrue(beat.opened)
        assertEquals(t0 + 7 * minute, beat.at)
        assertEquals(t0 + 7 * minute, watch().lastAliveAt)
        assertEquals(t0, watch().blindFrom)
        assertEquals(t0 + 7 * minute, watch().blindUntil)
    }

    @Test fun `caca K3a control - a reconnection with the robot paused records the signal of life and opens no window`() {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        settings.paused = true
        t = t0 + 7 * minute
        val beat = recordListenerConnected(settings, watch())
        assertFalse(beat.opened)
        assertEquals(t0 + 7 * minute, beat.at)
        assertEquals(t0 + 7 * minute, watch().lastAliveAt)
        assertEquals(0L, watch().blindUntil)
    }
}
