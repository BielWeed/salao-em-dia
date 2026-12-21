package com.barberflow.app.messaging

import android.content.Context
import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Caca K3d (21/12/2026): a liberacao da pausa por limite contra a RAM adiantada do `SharedPreferences`.
 *
 * `commit()` do `SharedPreferencesImpl` aplica a mudanca na memoria ANTES de gravar no disco e nao desfaz se a gravacao falhar. A
 * hipotese da revisao: com o disco recusando, a 1a liberacao falha mas a memoria ja tem a barreira; na 2a o editor nao teria mudanca,
 * o `commit()` devolveria `true` sem escrever e o `paused = false` iria para o disco com `robot_watch` velho.
 *
 * Estes testes usam o `SharedPreferencesImpl` REAL do Android 14 (Robolectric), com o disco quebrado de verdade (o caminho do arquivo
 * aponta para uma pasta que nao existe, e a gravacao falha como numa falha de E/S), nao um editor falso que recusa sem mexer na memoria
 * (o defeito do CacaK2bTest). O que se prova: enquanto o disco recusa, a liberacao NAO solta o robo, nem na 2a nem na 3a tentativa; e
 * quando o disco volta o arquivo de `robot_watch` ja tem a barreira e o sinal de vida ANTES de `paused = false` chegar a
 * `messaging_safety`. E que a liberacao faz UMA gravacao em `robot_watch` (barreira e sinal de vida juntos).
 */
class CacaK3dTest : BarberWaitingTestBase() {
    private val minute = 60_000L

    @Before fun clearWatchState() {
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun clearWatchStateAfter() {
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private val watchPrefs: SharedPreferences get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)

    private fun watch() = RobotWatchState(context, now = { t })

    /** O cenario do K1/J3: pausa por limite de 10:06 a 10:40; o relogio vai para as 10:42, com a pausa vencida e ainda por liberar. */
    private fun pausedUntilExpiredAt1042(): Long {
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
        t = t0 + 42 * minute
        return t0
    }

    @Test fun `caca K3d - the disk of robot_watch refuses the first, the second and the third try - the robot is never released without the barrier on disk`() {
        val t0 = pausedUntilExpiredAt1042()
        val disk = BrokenDisk(watchPrefs)
        disk.breakIt()

        // 1a tentativa: a memoria de robot_watch fica adiantada (barreira e sinal de vida), o disco recusa: segue pausado.
        assertTrue("1a: sem gravar a barreira o robo segue pausado", settings.paused)
        assertTrue("1a: o disco de messaging_safety segue pausado", diskBoolean(safetyDiskText(), "paused") == true)
        // 2a tentativa: o editor ja nao tem o que mudar (a memoria tem tudo), mas o disco ainda recusa: o commit NAO pode dizer que gravou.
        assertTrue("2a: o disco ainda recusa e o robo segue pausado", settings.paused)
        assertTrue("2a: o disco de messaging_safety segue pausado", diskBoolean(safetyDiskText(), "paused") == true)
        assertTrue("3a: idem", settings.paused)
        assertTrue("3a: o disco de messaging_safety segue pausado", diskBoolean(safetyDiskText(), "paused") == true)
        assertEquals("o arquivo de robot_watch no disco nao ganhou nada", null, diskLong(disk.diskText(), "blind_window_merge_barrier_at"))

        // O disco volta: a liberacao grava barreira e sinal de vida em robot_watch e SO ENTAO solta o robo.
        disk.heal()
        assertFalse("disco de volta: o robo e liberado", settings.paused)
        val onDisk = disk.diskText()
        assertEquals("a barreira ja esta no disco", t0 + 40 * minute, diskLong(onDisk, "blind_window_merge_barrier_at"))
        assertEquals("o sinal de vida ja esta no disco", t0 + 40 * minute, diskLong(onDisk, "listener_last_alive_at"))
        assertTrue("e o robo solto tambem esta no disco", diskBoolean(safetyDiskText(), "paused") == false)
    }

    @Test fun `caca K3d - the release writes the barrier and the signal of life in ONE commit to robot_watch, before releasing the robot`() {
        val t0 = pausedUntilExpiredAt1042()
        val before = sharedPrefsMemoryGeneration(watchPrefs)

        assertFalse("a pausa venceu: a leitura a libera", settings.paused)

        assertEquals("uma unica gravacao em robot_watch", before + 1, sharedPrefsMemoryGeneration(watchPrefs))
        val onDisk = diskTextOf("robot_watch")
        assertEquals(t0 + 40 * minute, diskLong(onDisk, "blind_window_merge_barrier_at"))
        assertEquals(t0 + 40 * minute, diskLong(onDisk, "listener_last_alive_at"))
    }

    private fun diskTextOf(name: String): String = sharedPrefsDiskText(context.getSharedPreferences(name, Context.MODE_PRIVATE))

    private fun safetyDiskText() = diskTextOf("messaging_safety")
}
