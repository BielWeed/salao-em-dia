package com.barberflow.app.messaging

import com.barberflow.app.AppStartup
import com.barberflow.app.data.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong

/**
 * Caca K4h (21/12/2026): a ligacao do SERVICO a reconexao sob a trava da pausa.
 *
 * O K3a provou `recordListenerConnected` (decide "abre janela?" e grava o sinal de vida sob a trava operacional, a mesma da pausa),
 * mas chamando a funcao direto. `WhatsAppNotificationService.onListenerConnected` podia voltar a ler `paused`, ler o relogio e gravar
 * o sinal de vida soltos (`onListenerConnectedHeartbeat` a antiga) sem derrubar nenhum teste. Este roda o SERVICO de verdade.
 *
 * A corrida e reproduzida sem esperar sorte, como no K3a: o relogio do servico e um gancho que, na PRIMEIRA leitura (a da reconexao),
 * solta uma "outra thread" (a dona toca em "Pausar") e espera ate 500 ms por ela. Sem a trava operacional em volta da leitura do
 * relogio ela termina dentro da leitura e a janela de cegueira acaba DEPOIS do inicio da pausa; com a trava ela fica bloqueada ate a
 * gravacao acabar.
 */
@Config(sdk = [34], shadows = [OperationalPendingIntentShadow::class])
class CacaK4hTest : BarberWaitingTestBase() {
    private val minute = 60_000L
    private val originalWatchdogClock = RobotWatchdog.clock
    private val originalWatchdogBackground = RobotWatchdog.background
    private val originalListenerBackground = WhatsAppNotificationService.background
    private val originalLicense = robotLicenseProvider
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalRebinder = AppStartup.listenerRebinder

    @Before fun setUpService() {
        context.getSharedPreferences("robot_watch", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.resetPendingForTest()
        KeepAlive.enabled = { false }
        KeepAlive.starter = { _, _ -> }
        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        WhatsAppNotificationService.background = { it.run() }
        RobotWatchdog.clock = { t }
        AppStartup.listenerRebinder = { }
    }

    @After fun tearDownService() {
        RobotWatchdog.clock = originalWatchdogClock
        RobotWatchdog.background = originalWatchdogBackground
        WhatsAppNotificationService.background = originalListenerBackground
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        AppStartup.listenerRebinder = originalRebinder
        context.getSharedPreferences("robot_watch", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        AppDatabase.resetForTest()
    }

    private fun watch() = RobotWatchState(context, now = { t })

    @Test fun `caca K4h - the owner pauses while the real service reconnects - the blind window ends before the pause and never reaches into it`() {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        assertTrue("o robo esta ligado e solto", !settings.paused && settings.operationalEnabled)

        // 10:05: o ouvinte reconecta. Na leitura do relogio, a dona toca em "Pausar" (10:03 para a outra thread; o relogio volta a 10:05).
        t = t0 + 5 * minute
        val pausedAt = AtomicLong(-1L)
        var other: Thread? = null
        val testThread = Thread.currentThread()
        var armed = true
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.activeNotificationsProvider = { emptyArray() }
            service.clock = {
                val read = t
                if (armed && Thread.currentThread() === testThread) {
                    armed = false
                    t = t0 + 3 * minute
                    other = Thread {
                        settings.paused = true
                        pausedAt.set(t)
                    }.also { it.start(); it.join(500) }
                    t = t0 + 5 * minute
                }
                read
            }
            service.onListenerConnected()
        } finally {
            controller.destroy()
        }
        other!!.join(5_000)

        assertTrue("a pausa da dona valeu", settings.paused)
        assertTrue("a pausa foi gravada", pausedAt.get() > 0L)
        assertEquals("a reconexao abriu a janela da queda (10:00..10:05)", t0, watch().blindFrom)
        assertTrue(
            "a janela de cegueira nao pode terminar depois do inicio da pausa: janela ate ${watch().blindUntil - t0}, pausa em ${pausedAt.get() - t0}",
            watch().blindUntil in 1..pausedAt.get(),
        )
    }

    @Test fun `caca K4h control - an ordinary reconnection through the service records the clock it read and opens the window of the fall`() {
        settings = MessagingSettings(context, now = { t })
        val t0 = clock
        t = t0
        watch().recordAlive(t0, force = true)
        t = t0 + 7 * minute
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.activeNotificationsProvider = { emptyArray() }
            service.clock = { t }
            service.onListenerConnected()
        } finally {
            controller.destroy()
        }
        assertEquals(t0 + 7 * minute, watch().lastAliveAt)
        assertEquals(t0, watch().blindFrom)
        assertEquals(t0 + 7 * minute, watch().blindUntil)
    }
}
