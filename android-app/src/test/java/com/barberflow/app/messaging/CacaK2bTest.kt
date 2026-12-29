package com.barberflow.app.messaging

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.After
import org.junit.Test

/**
 * Caca K2b (21/12/2026): a liberacao da pausa por limite e atomica no que importa para a janela de cegueira.
 *
 * Antes: `paused = false` era gravado (commit) e DEPOIS dois `apply()` separados em `robot_watch` gravavam a barreira e o sinal de
 * vida. Um processo que morria no meio deixava `paused = false` no disco sem o sinal de vida puxado: o processo novo nao liberava de
 * novo (ja estava liberado) e a janela abria a partir do sinal de vida antigo, DENTRO da pausa.
 *
 * Agora: a barreira e o sinal de vida vao num UNICO `commit()` em `robot_watch` ANTES do commit de `paused = false`. Morrer no meio
 * deixa o robo pausado e a liberacao roda de novo (sem mudar nada que ja gravou).
 *
 * Relogio `t` da base. A pausa vai de 10:06 a 10:40; o processo morre as 10:10; o cliente escreve as 10:20; o ouvinte volta as 10:42.
 */
class CacaK2bTest : BarberWaitingTestBase() {
    private val minute = 60_000L

    @Before fun clearWatchState() {
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun clearWatchStateAfter() {
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun watch() = RobotWatchState(context, now = { t })

    private fun procBlind() = OperationalMessageProcessor(
        db, gated, { !settings.paused }, now = { t }, onDispatch = { expected = it }, settings = settings,
        replyPacing = ReplyPacing.None,
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
        blindWindow = { at -> watch().activeBlindWindow(at) },
        blindResumeAt = { at -> watch().activeBlindResumeAt(at) },
    )

    private val safetyPrefs get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)

    // ---------- costura de falha: preferencias que podem recusar a gravacao ----------

    private class FlakyEditor(private val real: SharedPreferences.Editor, private val failing: () -> Boolean) : SharedPreferences.Editor {
        override fun putString(key: String, value: String?) = apply { real.putString(key, value) }
        override fun putStringSet(key: String, values: MutableSet<String>?) = apply { real.putStringSet(key, values) }
        override fun putInt(key: String, value: Int) = apply { real.putInt(key, value) }
        override fun putLong(key: String, value: Long) = apply { real.putLong(key, value) }
        override fun putFloat(key: String, value: Float) = apply { real.putFloat(key, value) }
        override fun putBoolean(key: String, value: Boolean) = apply { real.putBoolean(key, value) }
        override fun remove(key: String) = apply { real.remove(key) }
        override fun clear() = apply { real.clear() }
        /** Disco recusando a gravacao: nada chega ao arquivo. */
        override fun commit(): Boolean = if (failing()) false else real.commit()
        override fun apply() {
            if (failing()) throw IllegalStateException("disco recusou a gravacao")
            real.apply()
        }
    }

    private class FlakyPrefs(private val real: SharedPreferences, private val failing: () -> Boolean) : SharedPreferences by real {
        override fun edit(): SharedPreferences.Editor = FlakyEditor(real.edit(), failing)
    }

    /** Um `Context` cujas preferencias de `robot_watch` e/ou `messaging_safety` recusam gravar enquanto o teste mandar. */
    private class FlakyContext(base: Context) : ContextWrapper(base) {
        @Volatile var watchFails = false
        @Volatile var safetyFails = false
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val real = baseContext.getSharedPreferences(name, mode)
            return when (name) {
                "robot_watch" -> FlakyPrefs(real) { watchFails }
                "messaging_safety" -> FlakyPrefs(real) { safetyFails }
                else -> real
            }
        }
    }

    /** O cenario do K1/J3 ate o processo morrer no meio da pausa; devolve o "oi" que chegou nela. */
    private fun pauseAndProcessDies(): OperationalEvent {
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
        t = t0 + 10 * minute
        watch().recordAlive(t, force = true)
        return event("k2b-m1", "oi", time = t0 + 20 * minute)
    }

    private fun reconnectAt1042AndProcess(m1: OperationalEvent) = runBlocking {
        val t0 = clock
        t = t0 + 42 * minute
        val openWindow = settings.operationalEnabled && !settings.paused
        assertTrue("passou a hora do limite: o robo voltou sozinho", openWindow)
        assertTrue(watch().onListenerConnectedHeartbeat(at = t, openWindow = openWindow))
        procBlind().process(batch(m1), receivedAt = mapOf(m1.eventKey to t))
        assertEquals("a janela nasce do fim da pausa", t0 + 40 * minute, watch().blindFrom)
        assertTrue("o robo respondeu o que chegou durante a pausa por limite: ${sent()}", sent().isEmpty())
    }

    @Test fun `caca K2b - the watch file refuses the write - the robot stays paused and the release runs again once it can`() {
        val m1 = pauseAndProcessDies()
        val t0 = clock
        // Disco de VERDADE recusando (SharedPreferencesImpl real, caca K3d): o commit aplica na memoria antes de gravar e nao desfaz.
        val watchDisk = BrokenDisk(context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE))

        // 10:42: a liberacao nao consegue gravar a barreira e o sinal de vida: nao pode soltar o robo sem eles.
        t = t0 + 42 * minute
        watchDisk.breakIt()
        assertTrue("sem gravar a barreira o robo segue pausado", settings.paused)
        assertTrue("o disco ainda diz pausado", diskBoolean(sharedPrefsDiskText(safetyPrefs), "paused") == true)
        assertTrue("e continua sendo a pausa do limite por hora", settings.pausedOnlyForHourlyLimit())
        assertEquals("o sinal de vida no DISCO nao andou", t0 + 10 * minute, diskLong(watchDisk.diskText(), "listener_last_alive_at"))
        assertEquals("a barreira nao chegou ao disco", null, diskLong(watchDisk.diskText(), "blind_window_merge_barrier_at"))

        // O disco volta: a liberacao roda de novo e tudo fica como se nada tivesse falhado.
        watchDisk.heal()
        reconnectAt1042AndProcess(m1)
    }

    @Test fun `caca K2b - the process dies between the watch write and the paused write - still paused, and the release runs again unchanged`() {
        val m1 = pauseAndProcessDies()
        val t0 = clock
        val flaky = FlakyContext(context)
        settings = MessagingSettings(flaky, now = { t })

        // 10:42: a barreira e o sinal de vida (10:40) JA foram gravados; o `paused = false` nao chegou ao disco (o processo morreu ali).
        t = t0 + 42 * minute
        flaky.safetyFails = true
        val died = runCatching { settings.paused }
        assertTrue("a gravacao de `paused` falhou: ${died.getOrNull()}", died.isFailure)
        assertTrue("o disco ainda diz pausado: o processo novo libera de novo", safetyPrefs.getBoolean("paused", false))
        assertEquals("o sinal de vida ja foi puxado para o fim da pausa", t0 + 40 * minute, watch().lastAliveAt)

        // O processo novo le `paused`: a liberacao roda de novo, e rodar duas vezes nao muda nada.
        flaky.safetyFails = false
        assertFalse("a liberacao rodou de novo e soltou o robo", settings.paused)
        assertEquals("rodar a liberacao de novo nao mexe no sinal de vida", t0 + 40 * minute, watch().lastAliveAt)
        assertFalse(settings.paused)
        assertEquals("ler `paused` de novo (ja liberado) nao muda nada", t0 + 40 * minute, watch().lastAliveAt)
        reconnectAt1042AndProcess(m1)
    }

    // ---------- a dona religando: a mesma ordem ----------

    /** Queda de t0 a t0+5, a dona pausa em t0+6 e em t0+40 religa por um celular que falha como o teste mandar. */
    private fun ownerPausesThenDiskFails(): FlakyContext {
        val t0 = clock
        t = t0
        settings = MessagingSettings(context, now = { t })
        watch().recordAlive(t0, force = true)
        t = t0 + 5 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        t = t0 + 6 * minute
        settings.setPausedByOwner(context, true)
        t = t0 + 40 * minute
        return FlakyContext(context).also { settings = MessagingSettings(it, now = { t }) }
    }

    @Test fun `the process dies while the owner turns the robot on - the old window is already gone from the disk and the robot is still paused`() {
        val flaky = ownerPausesThenDiskFails()
        flaky.safetyFails = true
        assertTrue("a gravação de `paused` falhou", runCatching { settings.setPausedByOwner(context, false) }.isFailure)
        assertEquals("o disco ainda diz pausado", true, diskBoolean(sharedPrefsDiskText(safetyPrefs), "paused"))
        val disk = sharedPrefsDiskText(context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE))
        assertEquals("o sinal de vida já está no disco", t, diskLong(disk, "listener_last_alive_at"))
        assertEquals("a janela da queda já saiu do disco", 0L, diskLong(disk, "blind_window_from"))

        flaky.safetyFails = false
        settings.setPausedByOwner(context, false)
        assertFalse(settings.paused)
        t += 10 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        assertEquals("a janela nova nasce de quando ela religou", clock + 40 * minute, watch().blindFrom)
    }

    @Test fun `the watch file refuses the write - the owner cannot turn the robot on without it, and can once it writes`() {
        val flaky = ownerPausesThenDiskFails()
        flaky.watchFails = true
        assertTrue("não liga sem esquecer a queda antiga", runCatching { settings.setPausedByOwner(context, false) }.isFailure)
        assertEquals("segue pausado no disco", true, diskBoolean(sharedPrefsDiskText(safetyPrefs), "paused"))
        assertTrue(settings.paused)

        flaky.watchFails = false
        settings.setPausedByOwner(context, false)
        assertFalse(settings.paused)
        assertEquals(t, watch().lastAliveAt)
    }

    // ---------- o metodo novo: nunca recua, nunca inventa ----------

    @Test fun `caca K2b - releasing twice or with an older clock never lowers the barrier or the signal of life`() {
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        t = t0 + 5 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t)) // janela da queda: t0..t0+5
        assertTrue(watch().markPauseReleasedAndAlive(t0 + 40 * minute))
        assertEquals(t0 + 40 * minute, watch().lastAliveAt)
        // De novo, igual: nada muda.
        assertTrue(watch().markPauseReleasedAndAlive(t0 + 40 * minute))
        assertEquals(t0 + 40 * minute, watch().lastAliveAt)
        // Recuo pequeno (<= 10 min): nao baixa nem o sinal de vida nem a barreira.
        assertTrue(watch().markPauseReleasedAndAlive(t0 + 35 * minute))
        assertEquals(t0 + 40 * minute, watch().lastAliveAt)
        val watchPrefs = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
        assertEquals(t0 + 40 * minute, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))
        // Recuo alem da tolerancia (> 10 min, 3 min depois da 1a queda): puxa o sinal de vida para `at`, mantendo a barreira em 10:40.
        assertTrue(watch().markPauseReleasedAndAlive(t0 + 3 * minute))
        assertEquals(t0 + 3 * minute, watch().lastAliveAt)
        assertEquals(t0 + 40 * minute, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))
        // A barreira (10:40) segue valendo: a queda nova (reconexao as 10:50) nao junta com a janela que acabou as 10:05.
        t = t0 + 50 * minute
        assertTrue(watch().onListenerConnectedHeartbeat(at = t))
        assertEquals("a queda nova nasce do sinal de vida puxado, sem juntar com a de antes", t0 + 3 * minute, watch().blindFrom)
        assertEquals("sem juntar, a 1a reconexao e a propria reconexao nova", t0 + 50 * minute, watch().blindResumeAt)
    }

    @Test fun `caca K2b - releasing with no signal of life recorded yet does not invent one`() {
        assertEquals(0L, watch().lastAliveAt)
        assertTrue(watch().markPauseReleasedAndAlive(clock))
        assertEquals("sem sinal de vida anterior a liberacao nao cria um", 0L, watch().lastAliveAt)
    }
}
