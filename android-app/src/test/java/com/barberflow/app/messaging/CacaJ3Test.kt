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

    private val hourWindowPrefs get() = context.getSharedPreferences("messaging_safety", android.content.Context.MODE_PRIVATE)

    /**
     * A queda 10:00..10:29 ainda esta sendo atendida (o ouvinte esta CONECTADO) quando o limite por hora pausa o robo por 1 min 50 s.
     * Limpar a janela da queda ao fim da pausa recusaria por idade o chat dela, que e legitimo (G3 da revisao). A pausa so impede que
     * uma queda NOVA se junte a janela por cima do tempo pausado.
     */
    @Test fun `caca J3 - the hourly pause ends while the previous outage is still being answered - its window stays and its chat is answered`() = runBlocking {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        val u1 = t0 + 29 * minute
        t = u1
        assertTrue(watch().onListenerConnectedHeartbeat(at = u1))
        assertEquals(t0 to u1, watch().activeBlindWindow(u1))
        hourWindowPrefs.edit().putLong("op_hour_window", t0 - 29 * minute - 10_000L).commit()
        t = u1 + 10_000L
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.paused)
        t = u1 + minute
        watch().recordAlive(t)
        t = u1 + 2 * minute
        assertTrue("a pausa venceu", !settings.paused)

        t = u1 + 3 * minute
        val m1 = event("j3k-m1", "oi", time = t0 + 15 * minute)
        assertEquals("a janela da queda segue valendo depois da pausa", t0 to u1, watch().activeBlindWindow(t))
        procBlind().process(batch(m1), receivedAt = mapOf(m1.eventKey to t))
        assertEquals("o chat da queda ainda e respondido: ${sent()}", 1, sent().size)
    }

    /**
     * Furo achado pela Adega no desenho da barreira: com o robo pausado pelo limite (10:10..10:40) o ouvinte segue conectado e a
     * notificacao de OUTRO app grava o sinal de vida as 10:45, antes de alguem ler `paused`. A reconexao das 10:50 nao pode juntar
     * 10:00..10:50 so porque o sinal de vida veio depois da barreira: o "oi" das 10:25 e do tempo pausado.
     */
    @Test fun `caca J3 - a signal of life after the pause ended but before anyone read it does not let the windows merge`() = runBlocking {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        t = t0 - 20 * minute
        assertTrue(settings.claimOperationalReply(chat, t))
        t = t0
        watch().recordAlive(t0, force = true)
        t = t0 + 5 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        t = t0 + 10 * minute
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.paused)
        val m1 = event("j3l-m1", "oi", time = t0 + 25 * minute)

        // 10:45: a pausa venceu as 10:40 mas ninguem leu `paused`; outro app grava o sinal de vida.
        t = t0 + 45 * minute
        watch().recordAlive(t, force = true)
        // 10:50: o servico le `paused` (a liberacao acontece agora) e reconecta.
        t = t0 + 50 * minute
        val openWindow = settings.operationalEnabled && !settings.paused
        assertTrue("passou a hora do limite: o robo voltou sozinho", openWindow)
        assertTrue(watch().onListenerConnectedHeartbeat(at = t, openWindow = openWindow))
        procBlind().process(batch(m1), receivedAt = mapOf(m1.eventKey to t))

        assertTrue("o robo respondeu o que chegou durante a pausa: ${sent()}", sent().isEmpty())
        assertTrue("a janela nova nao volta por cima da pausa: ${watch().blindFrom}", watch().blindFrom >= t0 + 40 * minute)
    }

    /**
     * Relogio adiantado em dias e corrigido: a barreira gravada no futuro recusa juntar janelas ate o relogio real alcanca-la; o
     * comportamento cai no da limpeza cega (janela nova a partir do ultimo sinal de vida, sem juntar com a velha) e a janela nunca
     * fica "do futuro".
     */
    @Test fun `caca J3 - a barrier written with a clock set days ahead refuses merges but never opens a window in the future`() = runBlocking {
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        t = t0 + 5 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        assertEquals(t0 to (t0 + 5 * minute), watch().activeBlindWindow(t))
        // Relogio adiantado 3 dias: a pausa vence nele e grava a barreira la na frente.
        val ahead = t0 + 3 * 24 * 60 * minute
        watch().markPauseReleased(ahead)
        // Relogio corrigido: o sinal de vida volta para o tempo real e a proxima reconexao vem 10 min depois.
        t = t0 + 10 * minute
        watch().recordAlive(t, force = true)
        t = t0 + 20 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        val (from, until) = watch().activeBlindWindow(t)
        assertEquals("nao junta com a janela velha", t0 + 10 * minute, from)
        assertEquals(t, until)
    }

    @Test fun `caca J3 - clearing the blind window also clears the merge barrier`() = runBlocking {
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        t = t0 + 5 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        watch().markPauseReleased(t0 + 30 * minute)
        watch().clearBlindWindow()
        // sem barreira, uma 1a janela depois de limpa e uma queda nova seguem a regra normal de juntar
        t = t0 + 7 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        t = t0 + 9 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        assertEquals("a barreira foi zerada: as duas quedas juntam", t0 + 5 * minute, watch().activeBlindWindow(t).first)
    }

    /**
     * Caca K1 (reverte o max da barreira do J3): com o relogio certo, a liberacao da pausa por limite puxa o ultimo sinal de vida para o
     * FIM da pausa antes de a reconexao abrir a janela, entao a janela nova ja nasce de la, sem precisar do max(sinal de vida, barreira).
     * O processo morre DURANTE a pausa (10:10), o cliente escreve as 10:20 e o ouvinte volta as 10:42: o "oi" e do tempo pausado.
     */
    @Test fun `caca K1 - with the right clock the release of the pause already pulls the last signal of life to its end`() = runBlocking {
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
        assertTrue(settings.paused)
        // O processo morre as 10:10, no meio da pausa (10:06..10:40): esse e o ultimo sinal de vida gravado.
        t = t0 + 10 * minute
        watch().recordAlive(t, force = true)
        assertEquals(t0 + 10 * minute, watch().lastAliveAt)
        val m1 = event("k1-m1", "oi", time = t0 + 20 * minute)

        // 10:42: o servico le `paused` (a pausa vence ali) e so depois abre a janela.
        t = t0 + 42 * minute
        val openWindow = settings.operationalEnabled && !settings.paused
        assertTrue("passou a hora do limite: o robo voltou sozinho", openWindow)
        assertEquals("a liberacao puxou o sinal de vida para o fim da pausa", t0 + 40 * minute, watch().lastAliveAt)
        assertTrue(watch().onListenerConnectedHeartbeat(at = t, openWindow = openWindow))
        procBlind().process(batch(m1), receivedAt = mapOf(m1.eventKey to t))

        assertEquals("a janela nova nasce do fim da pausa, sem o max", t0 + 40 * minute to t, watch().activeBlindWindow(t))
        assertTrue("o robo respondeu o que chegou durante a pausa por limite: ${sent()}", sent().isEmpty())
    }

    /**
     * Caca K1, o dano que o max trazia: aparelho 1 h adiantado, a pausa por limite vence as 11:05 FALSAS (a barreira fica em 11:05) e a
     * rede corrige o relogio para 10:07. Uma queda real das 10:50 as 11:15, e um cliente escreve as 10:55. Sem o max a janela nasce do
     * ultimo sinal de vida (10:50) e o cliente e respondido; com o max ela nasceria em 11:05 e o cliente ficaria sem resposta.
     * Sem relogio monotonico nao ha como separar esse cliente do que chegou na pausa: o desempate e o comportamento aprovado antes.
     */
    @Test fun `caca K1 - clock set an hour ahead and then corrected - the customer of the real outage is answered`() = runBlocking {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        // Uma queda anterior (09:55..10:00) deixa uma janela que termina ANTES da barreira.
        t = t0 - 5 * minute
        watch().recordAlive(t, force = true)
        t = t0
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        // O relogio vai 1 h para a frente (10:01 vira 11:01). O limite pausa as 11:02 e a hora de respostas comecou as 10:10.
        hourWindowPrefs.edit().putLong("op_hour_window", t0 + 5 * minute).commit()
        t = t0 + 62 * minute
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.paused)
        watch().recordAlive(t, force = true)
        // 11:06 falsas: a pausa vence (barreira em 11:05) e o sinal de vida vai para la.
        t = t0 + 66 * minute
        assertTrue("a pausa venceu", !settings.paused)
        assertEquals(t0 + 65 * minute, watch().lastAliveAt)
        // A rede corrige o relogio: 10:07. O proximo sinal de vida grava o horario certo, antes da barreira.
        t = t0 + 7 * minute
        watch().recordAlive(t, force = true)
        // Queda real: o ultimo sinal de vida e das 10:50; o cliente escreve as 10:55 e o ouvinte volta as 11:15.
        t = t0 + 50 * minute
        watch().recordAlive(t, force = true)
        val m1 = event("k1-m2", "oi", time = t0 + 55 * minute)
        t = t0 + 75 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        procBlind().process(batch(m1), receivedAt = mapOf(m1.eventKey to t))

        assertEquals("a janela nasce do ultimo sinal de vida", t0 + 50 * minute to t, watch().activeBlindWindow(t))
        assertEquals("o cliente da queda real e respondido: ${sent()}", 1, sent().size)
    }
}
