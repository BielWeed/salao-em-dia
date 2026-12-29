package com.barberflow.app.messaging

import android.content.Context
import android.content.SharedPreferences
import com.barberflow.app.data.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric

/**
 * Caca K2a (21/12/2026): o sinal de vida do vigia nao pode regredir para dentro de uma pausa que acabou de ser liberada.
 *
 * Corrida: a pausa por limite vai de 10:06 a 10:40. O vigia le o relogio as 10:30 e perde a vez; as 10:41 o ouvinte reconecta e a
 * leitura de `paused` libera a pausa (o ultimo sinal de vida vai para 10:40, a barreira tambem). O vigia volta e grava o `10:30` que
 * ja tinha lido: o sinal de vida regride para DENTRO da pausa e a reconexao seguinte abre a janela de cegueira a partir dali, e o
 * robo responde o que chegou com ele parado pelo limite.
 *
 * Como a corrida e reproduzida sem thread: o vigia grava `nextTickAt = 0` ENTRE a leitura do relogio e a gravacao do sinal de vida.
 * Um ouvinte de `robot_watch` nessa chave faz o papel "da outra thread" nesse instante (move o relogio e le `paused`).
 */
class CacaK2aTest : BarberWaitingTestBase() {
    private val minute = 60_000L

    private val originalLicense = robotLicenseProvider
    private val originalWatchdogClock = RobotWatchdog.clock
    private val originalRebinder = com.barberflow.app.AppStartup.listenerRebinder
    private val originalKeepAlive = KeepAlive.enabled
    private var holdListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val watchPrefs: SharedPreferences get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)

    @Before fun configure() {
        watchPrefs.edit().clear().commit()
        robotLicenseProvider = { true }
        KeepAlive.enabled = { false }
        com.barberflow.app.AppStartup.listenerRebinder = { }
        RobotWatchdog.clock = { t }
    }

    @After fun restore() {
        holdListener?.let { watchPrefs.unregisterOnSharedPreferenceChangeListener(it) }
        holdListener = null
        robotLicenseProvider = originalLicense
        RobotWatchdog.clock = originalWatchdogClock
        com.barberflow.app.AppStartup.listenerRebinder = originalRebinder
        KeepAlive.enabled = originalKeepAlive
        WhatsAppNotificationService.activeInstance = null
        watchPrefs.edit().clear().commit()
        AppDatabase.resetForTest()
    }

    private fun watch() = RobotWatchState(context, now = { t })

    private fun procBlind() = OperationalMessageProcessor(
        db, gated, { !settings.paused }, now = { t }, onDispatch = { expected = it }, settings = settings,
        replyPacing = ReplyPacing.None,
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
        blindWindow = { at -> watch().activeBlindWindow(at) },
        blindResumeAt = { at -> watch().activeBlindResumeAt(at) },
    )

    /** Um ouvinte vivo NESTE processo: e o que faz o vigia gravar o sinal de vida. */
    private fun liveListener() {
        val service = Robolectric.buildService(WhatsAppNotificationService::class.java).create().get()
        WhatsAppNotificationService.activeInstance = service
        assertTrue(WhatsAppNotificationService.isLiveListenerConnected())
    }

    /**
     * Quando o vigia zera o carimbo do alarme (entre a leitura do relogio e a gravacao do sinal de vida), "a outra thread" anda o
     * relogio para [releaseAt] e le `paused`, que libera a pausa vencida.
     */
    private fun otherThreadReleasesThePauseWhenTheWatchdogClearsItsAlarm(releaseAt: Long, released: BooleanArray) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "watchdog_next_tick_at" && !released[0]) {
                released[0] = true
                t = releaseAt
                assertTrue("a pausa venceu: a leitura de `paused` a libera", !settings.paused)
            }
        }
        holdListener = listener
        watchPrefs.registerOnSharedPreferenceChangeListener(listener)
    }

    @Test fun `caca K2a - the watchdog that read the clock inside the pause does not write it over the release of the pause`() = runBlocking {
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
        val m1 = event("k2a-m1", "oi", time = t0 + 20 * minute)

        liveListener()
        watch().nextTickAt = t0 + 30 * minute // o carimbo do alarme que esta rodada vai consumir
        val released = BooleanArray(1)
        otherThreadReleasesThePauseWhenTheWatchdogClearsItsAlarm(releaseAt = t0 + 41 * minute, released = released)

        // 10:30: o vigia le o relogio, dentro da pausa. Antes de gravar o sinal de vida, a pausa e liberada (10:41).
        t = t0 + 30 * minute
        RobotWatchdog.run(context)

        assertTrue("a corrida foi reproduzida: a pausa foi liberada no meio da rodada do vigia", released[0])
        assertTrue(
            "o sinal de vida nao pode voltar para dentro da pausa (10:30): ${watch().lastAliveAt - t0}",
            watch().lastAliveAt >= t0 + 40 * minute,
        )

        // 10:42: o ouvinte reconecta; a janela nasce do fim da pausa e o "oi" das 10:20 (do tempo pausado) nao e respondido.
        t = t0 + 42 * minute
        val openWindow = settings.operationalEnabled && !settings.paused
        assertTrue(openWindow)
        assertTrue(watch().onListenerConnectedHeartbeat(at = t, openWindow = openWindow))
        procBlind().process(batch(m1), receivedAt = mapOf(m1.eventKey to t))

        assertTrue("a janela nao nasce dentro da pausa: ${watch().blindFrom - t0}", watch().blindFrom >= t0 + 40 * minute)
        assertTrue("o robo respondeu o que chegou durante a pausa por limite: ${sent()}", sent().isEmpty())
    }

    /** Controle: sem a corrida (o vigia le o relogio depois da liberacao) o sinal de vida e o do vigia e nada muda. */
    @Test fun `caca K2a control - a watchdog round with no release in between records the clock of the round`() = runBlocking {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        liveListener()
        t = t0 + 30 * minute
        RobotWatchdog.run(context)
        assertEquals("o vigia grava o relogio da propria rodada", t0 + 30 * minute, watch().lastAliveAt)
    }
}
