package com.barberflow.app.messaging

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * Caca H3 (20/12/2026): a janela de cegueira de uma queda NAO pode alcancar o tempo em que a dona tinha o robo pausado (ou
 * desligado). O que chegou nesse periodo e dela e nunca e respondido depois, nem quando uma 2a reconexao dentro de 60 min
 * junta as janelas (`minOf(blindFrom, lastAliveAt)` puxava o inicio de volta por cima da pausa).
 *
 * Linha do tempo (t0 = 10:00): 1a queda 10:00..10:05; a dona pausa as 10:10 e o ouvinte morre; o cliente escreve as 10:25;
 * a dona despausa as 10:40; o ouvinte volta as 10:50. Tudo pelo caminho real: MessagingSettings + RobotWatchState +
 * OperationalMessageProcessor, com o mesmo relogio `t`.
 */
class PauseBlindWindowTest : BarberWaitingTestBase() {
    private val minute = 60_000L

    @Before fun prepare() {
        context.getSharedPreferences("robot_watch", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        // O sinal de vida gravado ao despausar usa o relogio do teste, nao o do sistema.
        settings = MessagingSettings(context, now = { t })
    }

    @After fun clearWatchAfter() {
        context.getSharedPreferences("robot_watch", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun watch() = RobotWatchState(context, now = { t })

    /** O processador do servico com a janela de cegueira lida do mesmo estado de vigia que o servico usa. */
    private fun procBlind() = OperationalMessageProcessor(
        db, gated, { !settings.paused }, now = { t }, onDispatch = { expected = it }, settings = settings,
        replyPacing = ReplyPacing.None,
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
        blindWindow = { at -> watch().activeBlindWindow(at) },
        blindResumeAt = { at -> watch().activeBlindResumeAt(at) },
    )

    /** 1a queda 10:00..10:05, com o robo ligado e sem pausa: grava a janela cega. */
    private fun firstOutage(t0: Long) {
        t = t0
        watch().recordAlive(t0, force = true)
        t = t0 + 5 * minute
        assertTrue("a 1a queda abre a janela", watch().onListenerConnectedHeartbeat(at = t))
        assertEquals(t0 to t, watch().activeBlindWindow(t))
    }

    /** Despausa como a dona (10:40), reconecta o ouvinte (10:50) e entrega [m] ao processador, visto a 1a vez agora. */
    private suspend fun backOnAndReconnect(t0: Long, m: OperationalEvent, unpause: () -> Unit) {
        t = t0 + 40 * minute
        unpause()
        t = t0 + 50 * minute
        assertTrue("o ouvinte reabre a janela ao voltar", watch().onListenerConnectedHeartbeat(at = t))
        procBlind().process(batch(m), receivedAt = mapOf(m.eventKey to t))
    }

    /** Depois do conserto o robo segue normal: uma mensagem nova e respondida UMA vez. */
    private suspend fun nextTurnIsAnswered(vararg earlier: OperationalEvent, earlierSeenAt: Long) {
        t += 2_000L
        val fresh = event("next-turn", "oi de novo", time = t - 500L)
        val seen = earlier.associate { it.eventKey to earlierSeenAt } + (fresh.eventKey to t)
        procBlind().process(batch(*earlier, fresh), receivedAt = seen)
        assertEquals("a mensagem nova recebe uma resposta so: ${sent()}", 1, sent().size)
    }

    // ---------- (a) pausa da dona ----------

    @Test fun `pause - a message that arrived while the owner had the robot paused is not answered after the windows merge`() = runBlocking {
        val t0 = clock
        firstOutage(t0)
        t = t0 + 10 * minute
        settings.setPausedByOwner(context, true)
        val m1 = event("pa-m1", "oi", time = t0 + 25 * minute)

        backOnAndReconnect(t0, m1) { settings.setPausedByOwner(context, false) }

        assertTrue("o robo respondeu o que chegou com a dona pausando: ${sent()}", sent().isEmpty())
        assertEquals("a janela nova nasce do despausar, nao da 1a queda", t0 + 40 * minute, watch().blindFrom)
        nextTurnIsAnswered(m1, earlierSeenAt = t0 + 50 * minute)
    }

    // ---------- (b) desligar e ligar ----------

    @Test fun `switching the robot off and on - a message that arrived while it was off is not answered after the windows merge`() = runBlocking {
        val t0 = clock
        firstOutage(t0)
        t = t0 + 10 * minute
        settings.operationalEnabled = false
        val m1 = event("pb-m1", "oi", time = t0 + 25 * minute)

        backOnAndReconnect(t0, m1) {
            settings.operationalEnabled = true
            settings.setPausedByOwner(context, false)
        }

        assertTrue("o robo respondeu o que chegou com ele desligado: ${sent()}", sent().isEmpty())
        assertEquals(t0 + 40 * minute, watch().blindFrom)
        nextTurnIsAnswered(m1, earlierSeenAt = t0 + 50 * minute)
    }

    // ---------- (b2) manutencao desfeita: NAO e a pausa da dona, a janela da queda segue valendo ----------

    @Test fun `maintenance undone in seconds - the window of the outage stays and the message of the outage is still answered`() = runBlocking {
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        val u1 = t0 + 20 * minute
        t = u1
        assertTrue(watch().onListenerConnectedHeartbeat(at = u1))
        val m0 = event("pm-m0", "oi", time = t0 + 5 * minute)
        t = u1 + 10_000L
        val undo = settings.pauseForMaintenance()
        assertTrue(settings.paused)
        t = u1 + 15_000L
        undo()
        assertEquals("a manutencao desfeita mantem a memoria do robo, janela cega inclusive", t0 to u1, watch().activeBlindWindow(t))
        t = u1 + 20_000L
        procBlind().process(batch(m0), receivedAt = mapOf(m0.eventKey to u1))
        assertEquals("a mensagem da queda (15 min) ainda e respondida: ${sent()}", 1, sent().size)
    }

    @Test fun `maintenance undone in seconds - a second outage right after still joins the windows and answers the first message`() = runBlocking {
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        val u1 = t0 + 20 * minute
        t = u1
        assertTrue(watch().onListenerConnectedHeartbeat(at = u1))
        val m0 = event("pm2-m0", "oi", time = t0 + 5 * minute)
        t = u1 + 10_000L
        val undo = settings.pauseForMaintenance()
        t = u1 + 15_000L
        undo()
        t = u1 + 30_000L
        watch().recordAlive(t, force = true)
        val u2 = u1 + 60_000L
        t = u2
        assertTrue(watch().onListenerConnectedHeartbeat(at = u2))
        assertEquals("as janelas se juntam", t0 to u2, watch().activeBlindWindow(t))
        procBlind().process(batch(m0), receivedAt = mapOf(m0.eventKey to u1))
        assertEquals("a mensagem da 1a queda ainda e respondida: ${sent()}", 1, sent().size)
    }

    // ---------- (c) controles: o que NAO pode mudar ----------

    @Test fun `control - two outages in a row without any pause still join the windows and answer the message of the first one`() = runBlocking {
        val t0 = clock
        // A dona pausou e religou ANTES da 1a queda: isso nao pode estragar a juncao que vem depois.
        t = t0 - 30 * minute
        settings.setPausedByOwner(context, true)
        t = t0 - 20 * minute
        settings.setPausedByOwner(context, false)
        firstOutage(t0)
        val mB = event("pc-b", "oi", time = t0 + 3 * minute)
        val u1 = t0 + 5 * minute

        t = u1 + 2_000L
        watch().recordAlive(t, force = true)
        val u2 = u1 + 4_000L
        t = u2
        assertTrue(watch().onListenerConnectedHeartbeat(at = u2))
        assertEquals("as janelas se juntam", t0 to u2, watch().activeBlindWindow(t))

        procBlind().process(batch(mB), receivedAt = mapOf(mB.eventKey to u1))
        assertEquals("a mensagem da 1a queda (fila em RAM) ainda e respondida: ${sent()}", 1, sent().size)
    }

    @Test fun `control - setting paused to false while the robot is already running keeps the blind window`() = runBlocking {
        val t0 = clock
        firstOutage(t0)
        val u1 = t0 + 5 * minute

        t = u1 + 3 * minute
        settings.paused = false
        settings.setPausedByOwner(context, false)

        assertEquals("sem transicao pausado->ligado a janela fica", t0 to u1, watch().activeBlindWindow(t))
    }

    // ---------- (d) limite aceito ----------

    @Test fun `accepted limit - a message of the first outage still unanswered when the owner paused is not revived after the pause`() = runBlocking {
        val t0 = clock
        firstOutage(t0)
        val m0 = event("pd-m0", "oi", time = t0 + 3 * minute) // chegou na 1a queda, o robo a viu as 10:05 mas ela so estava na fila em RAM
        t = t0 + 10 * minute
        settings.setPausedByOwner(context, true)

        backOnAndReconnect(t0, m0) { settings.setPausedByOwner(context, false) }

        // A janela e UM intervalo: nao ha como guardar 10:00..10:05 e excluir 10:10..10:40 sem tambem soltar o que a dona
        // pausou. A regra "o que chegou com o robo pausado e dela" vence. Sem a janela a mensagem das 10:03 cai na regra
        // normal e e recusada: 37 min de idade passam dos 30 min de quem chegou fresco (e, se a hora de chegada se perdeu,
        // dos 5 min de quem chegou velho).
        assertTrue("limite aceito: ${sent()}", sent().isEmpty())
    }
}
