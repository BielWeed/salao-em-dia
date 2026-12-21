package com.barberflow.app.messaging

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Caca J3 (20/12/2026): o fim da pausa do limite por hora tem a mesma regra do despausar da dona (PauseBlindWindowTest, caca H3): a
 * janela de cegueira de uma queda ANTERIOR a pausa some. Sem isso, a reconexao dentro de 60 min da queda junta a janela velha com a
 * nova e o inicio volta por cima da pausa, respondendo o que chegou com o robo parado pelo limite.
 *
 * Relogio `t` da base.
 */
class CacaJ3Test : BarberWaitingTestBase() {
    private val minute = 60_000L

    @Before fun clearWatchState() {
        context.getSharedPreferences("robot_watch", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun clearWatchStateAfter() {
        context.getSharedPreferences("robot_watch", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }


    private fun watch() = RobotWatchState(context, now = { t })

    private fun procBlind() = OperationalMessageProcessor(
        db, gated, { !settings.paused }, now = { t }, onDispatch = { expected = it }, settings = settings,
        replyPacing = ReplyPacing.None,
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
        blindWindow = { at -> watch().activeBlindWindow(at) },
        blindResumeAt = { at -> watch().activeBlindResumeAt(at) },
    )

    /**
     * 1a queda 10:00..10:05; a hora de respostas comecou as 09:40 (o limite estoura as 10:06 e libera as 10:40); o ouvinte morre as
     * 10:10; o cliente escreve as 10:20, com o robo parado pelo limite; o ouvinte volta as 10:42.
     */
    @Test fun `caca J3 - the hourly limit pause ends by itself - what arrived during the pause is not answered after the windows merge`() = runBlocking {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        t = t0 - 20 * minute
        assertTrue("a hora de respostas comeca as 09:40", settings.claimOperationalReply(chat, t))
        t = t0
        watch().recordAlive(t0, force = true)
        t = t0 + 5 * minute
        assertTrue("a 1a queda abre a janela", watch().onListenerConnectedHeartbeat(at = t))
        assertEquals(t0 to t, watch().activeBlindWindow(t))

        t = t0 + 6 * minute
        settings.pauseForGlobalHourlyLimit()
        assertTrue("o limite da hora pausou o robo", settings.paused)
        t = t0 + 10 * minute
        watch().recordAlive(t, force = true)
        val m1 = event("j3-m1", "oi", time = t0 + 20 * minute)

        // 10:42: o ouvinte volta (o servico le `paused` antes de abrir a janela: a pausa vence sozinha ali).
        t = t0 + 42 * minute
        val openWindow = settings.operationalEnabled && !settings.paused
        assertTrue("passou a hora do limite: o robo voltou sozinho", openWindow)
        assertTrue(watch().onListenerConnectedHeartbeat(at = t, openWindow = openWindow))
        procBlind().process(batch(m1), receivedAt = mapOf(m1.eventKey to t))

        assertTrue("o robo respondeu o que chegou com ele parado pelo limite da hora: ${sent()}", sent().isEmpty())
        assertTrue("a janela nova nasce da volta, nao da 1a queda: ${watch().blindFrom}", watch().blindFrom >= t0 + 30 * minute)
    }

    @Test fun `caca J3 control - a hourly pause that has not ended keeps the window and the robot stays paused`() = runBlocking {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        t = t0 - 20 * minute
        assertTrue(settings.claimOperationalReply(chat, t))
        t = t0
        watch().recordAlive(t0, force = true)
        t = t0 + 5 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        t = t0 + 6 * minute
        settings.pauseForGlobalHourlyLimit()
        t = t0 + 20 * minute
        assertTrue("ainda dentro da hora: segue pausado", settings.paused)
        assertEquals("a pausa que nao venceu nao mexe na janela", t0 to (t0 + 5 * minute), watch().activeBlindWindow(t))
    }
}
