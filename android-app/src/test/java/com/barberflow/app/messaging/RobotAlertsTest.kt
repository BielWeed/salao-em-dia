package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.ZoneId

/**
 * O aviso ao dono quando o robô para (spec aprovada 17/12): textos aprovados palavra por palavra, canal certo,
 * um toque por parada, e NUNCA quebrar nada quando o celular não deixa avisar.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobotAlertsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    // 14/11/2023 22:13:20 UTC = 19:13:20 em Brasília.
    private var clock = 1_700_000_000_000L
    private val minute = 60_000L

    private fun alerts() = RobotAlerts(context, now = { clock }, zone = { saoPaulo })
    private fun posted(): Notification? = shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.bigText() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
    private fun channelOf(id: String): NotificationChannel = requireNotNull(manager.getNotificationChannel(id))

    @Before fun configuredRobot() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun tearDown() {
        MessagingSettings(context).setListenerConnected(false)
    }

    // ---------- textos, canal e forma (spec A) ----------

    @Test fun `approved texts are word for word`() {
        assertEquals("O robô parou de responder no WhatsApp", RobotAlerts.TITLE_STOPPED)
        assertEquals(
            "Algumas respostas não saíram e ele parou por segurança. Toque aqui, confira as conversas e ligue o robô de novo.",
            RobotAlerts.TEXT_FALHAS,
        )
        assertEquals("O celular desligou o robô. Toque aqui para ligar de novo.", RobotAlerts.TEXT_DESCONECTADO)
        assertEquals(
            "O celular tirou a permissão de ler as mensagens. Toque aqui e siga o passo a passo para liberar de novo.",
            RobotAlerts.TEXT_PERMISSAO,
        )
        // 20:00 em Brasília = 23:00 UTC.
        val resumeAt = clock + 47 * minute
        assertEquals("Robô em pausa até 20:00", RobotAlerts.pauseTitle(resumeAt, saoPaulo))
        assertEquals(
            "Chegaram muitas mensagens de uma vez. Para proteger o número do salão, ele volta sozinho às 20:00. " +
                "Quem escrever até lá fica sem resposta automática.",
            RobotAlerts.pauseText(resumeAt, saoPaulo),
        )
    }

    @Test fun `each stop kind posts its own approved text on the loud channel with public visibility and big text`() {
        val expected = mapOf(
            RobotAlertKind.FALHAS to RobotAlerts.TEXT_FALHAS,
            RobotAlertKind.DESCONECTADO to RobotAlerts.TEXT_DESCONECTADO,
            RobotAlertKind.PERMISSAO to RobotAlerts.TEXT_PERMISSAO,
        )
        for ((kind, text) in expected) {
            clock += 40 * minute // fora da guarda de 30 min: cada um toca
            val alerts = alerts()
            assertTrue("$kind deve ser postado", alerts.raise(kind))
            val notification = requireNotNull(posted())
            assertEquals(RobotAlerts.CHANNEL_PARADO, notification.channelId)
            assertEquals("O robô parou de responder no WhatsApp", notification.title())
            assertEquals(text, notification.bigText())
            assertEquals(Notification.VISIBILITY_PUBLIC, notification.visibility)
            assertEquals("android.app.Notification\$BigTextStyle", notification.extras.getString(Notification.EXTRA_TEMPLATE))
            assertEquals(R.drawable.ic_stat_robo, notification.icon)
            alerts.clear()
        }
    }

    @Test fun `alert never carries a customer name or any extra text`() {
        alerts().raise(RobotAlertKind.FALHAS)
        val extras = requireNotNull(posted()).extras
        assertNull(extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertNull(extras.getCharSequence(Notification.EXTRA_INFO_TEXT))
        assertNull(extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
        assertFalse(extras.containsKey(Notification.EXTRA_MESSAGES))
        assertEquals(RobotAlerts.TITLE_STOPPED, extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    @Test fun `tapping the alert opens MainActivity with an immutable PendingIntent`() {
        alerts().raise(RobotAlertKind.DESCONECTADO)
        val pending: PendingIntent = requireNotNull(requireNotNull(posted()).contentIntent)
        val shadow = shadowOf(pending)
        assertTrue(shadow.isActivityIntent)
        assertEquals(MainActivity::class.java.name, shadow.savedIntent.component!!.className)
        assertTrue("FLAG_IMMUTABLE", shadow.flags and PendingIntent.FLAG_IMMUTABLE != 0)
    }

    @Test fun `DESCONECTADO and PERMISSAO open RoboGuia with their own requestCode while other kinds keep their targets`() {
        val alerts = alerts()
        val pendings = linkedMapOf<RobotAlertKind, PendingIntent>()
        val requestCodes = linkedMapOf<RobotAlertKind, Int>()

        val order = listOf(
            RobotAlertKind.FALHAS,
            RobotAlertKind.PAUSA_HORA,
            RobotAlertKind.ATIVACAO,
            RobotAlertKind.TESTE_VENCIDO,
            RobotAlertKind.PLANO_VENCIDO,
            RobotAlertKind.DESCONECTADO,
            RobotAlertKind.PERMISSAO,
        )
        for (kind in order) {
            clock += 40 * minute
            val resumeAt = if (kind == RobotAlertKind.PAUSA_HORA) clock + 40 * minute else null
            assertTrue("$kind deve ser postado", alerts.raise(kind, resumeAt = resumeAt))
            val pending = requireNotNull(requireNotNull(posted()).contentIntent)
            val shadow = shadowOf(pending)
            assertTrue(shadow.isActivityIntent)
            assertEquals(MainActivity::class.java.name, shadow.savedIntent.component!!.className)
            assertTrue("FLAG_IMMUTABLE", shadow.flags and PendingIntent.FLAG_IMMUTABLE != 0)
            assertTrue("FLAG_UPDATE_CURRENT", shadow.flags and PendingIntent.FLAG_UPDATE_CURRENT != 0)
            pendings[kind] = pending
            requestCodes[kind] = shadow.requestCode

            when (kind) {
                RobotAlertKind.DESCONECTADO, RobotAlertKind.PERMISSAO -> {
                    assertTrue("$kind deve abrir RoboGuia", MainActivity.wantsOpenRoboGuia(shadow.savedIntent))
                    assertFalse("$kind não deve abrir Ativação", MainActivity.wantsOpenActivation(shadow.savedIntent))
                    assertFalse("$kind não deve abrir Atualizações", MainActivity.wantsOpenUpdates(shadow.savedIntent))
                    val intentFlags = shadow.savedIntent.flags
                    assertTrue(intentFlags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
                    assertTrue(intentFlags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
                    assertTrue(intentFlags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
                }
                RobotAlertKind.ATIVACAO, RobotAlertKind.TESTE_VENCIDO, RobotAlertKind.PLANO_VENCIDO -> {
                    assertTrue("$kind continua abrindo Ativação", MainActivity.wantsOpenActivation(shadow.savedIntent))
                    assertFalse("$kind não deve abrir RoboGuia", MainActivity.wantsOpenRoboGuia(shadow.savedIntent))
                }
                RobotAlertKind.FALHAS, RobotAlertKind.PAUSA_HORA -> {
                    assertFalse("$kind não deve abrir RoboGuia", MainActivity.wantsOpenRoboGuia(shadow.savedIntent))
                    assertFalse("$kind não deve abrir Ativação", MainActivity.wantsOpenActivation(shadow.savedIntent))
                    assertFalse("$kind não deve abrir Atualizações", MainActivity.wantsOpenUpdates(shadow.savedIntent))
                }
            }
            alerts.clear()
        }

        // RequestCode próprio para RoboGuia: distinto de abrir o app (FALHAS/PAUSA_HORA) e de abrir Ativação.
        val roboGuiaRequestCode = requestCodes.getValue(RobotAlertKind.DESCONECTADO)
        assertEquals(roboGuiaRequestCode, requestCodes.getValue(RobotAlertKind.PERMISSAO))
        assertNotEquals(roboGuiaRequestCode, requestCodes.getValue(RobotAlertKind.FALHAS))
        assertNotEquals(roboGuiaRequestCode, requestCodes.getValue(RobotAlertKind.PAUSA_HORA))
        assertNotEquals(roboGuiaRequestCode, requestCodes.getValue(RobotAlertKind.ATIVACAO))

        // Posta FALHAS de novo por último para provar que FLAG_UPDATE_CURRENT não sobrescreve o PendingIntent de RoboGuia.
        clock += 40 * minute
        assertTrue(alerts.raise(RobotAlertKind.FALHAS))
        assertTrue(
            "PendingIntent de DESCONECTADO preserva EXTRA_OPEN_ROBO_GUIA",
            MainActivity.wantsOpenRoboGuia(shadowOf(pendings.getValue(RobotAlertKind.DESCONECTADO)).savedIntent),
        )
        assertTrue(
            "PendingIntent de PERMISSAO preserva EXTRA_OPEN_ROBO_GUIA",
            MainActivity.wantsOpenRoboGuia(shadowOf(pendings.getValue(RobotAlertKind.PERMISSAO)).savedIntent),
        )
        assertFalse(
            "PendingIntent de FALHAS continua sem EXTRA_OPEN_ROBO_GUIA",
            MainActivity.wantsOpenRoboGuia(shadowOf(pendings.getValue(RobotAlertKind.FALHAS)).savedIntent),
        )
        assertTrue(
            "PendingIntent de ATIVACAO continua com EXTRA_OPEN_ACTIVATION",
            MainActivity.wantsOpenActivation(shadowOf(pendings.getValue(RobotAlertKind.ATIVACAO)).savedIntent),
        )
    }

    @Test fun `channels have the approved names and importance`() {
        alerts().raise(RobotAlertKind.FALHAS)
        clock += 10 * minute
        alerts().raise(RobotAlertKind.PAUSA_HORA, resumeAt = clock + 40 * minute)
        val loud = channelOf("robo_parado")
        assertEquals("Robô parou", loud.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_HIGH, loud.importance)
        assertEquals(Notification.VISIBILITY_PUBLIC, loud.lockscreenVisibility)
        assertTrue("robo_parado deve vibrar", loud.shouldVibrate())
        val quiet = channelOf("robo_pausa")
        assertEquals("Pausas do robô", quiet.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_LOW, quiet.importance)
        assertFalse("robo_pausa não deve vibrar", quiet.shouldVibrate())
    }

    @Test fun `the hourly pause alert is silent, titled with the local resume time and times out by itself`() {
        val resumeAt = clock + 47 * minute
        assertTrue(alerts().raise(RobotAlertKind.PAUSA_HORA, resumeAt))
        val notification = requireNotNull(posted())
        assertEquals(RobotAlerts.CHANNEL_PAUSA, notification.channelId)
        assertEquals("Robô em pausa até 20:00", notification.title())
        assertEquals(RobotAlerts.pauseText(resumeAt, saoPaulo), notification.bigText())
        assertEquals(47 * minute, notification.timeoutAfter)
        assertEquals("a pausa da hora nunca toca", 0L, RobotAlertsLastSound.read(context))
    }

    @Test fun `a ringing alert that replaces a silent one on the same id is not marked only-alert-once, a silent one is`() {
        assertTrue(alerts().raise(RobotAlertKind.PAUSA_HORA, resumeAt = clock + 40 * minute))
        assertTrue("a pausa da hora fica quieta", requireNotNull(posted()).flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)

        assertTrue(alerts().raise(RobotAlertKind.PERMISSAO))
        val ringing = requireNotNull(posted())
        assertEquals(RobotAlerts.CHANNEL_PARADO, ringing.channelId)
        assertEquals(
            "trocar o aviso quieto pelo grave no mesmo id tem de poder tocar",
            0,
            ringing.flags and Notification.FLAG_ONLY_ALERT_ONCE,
        )
    }

    @Test fun `a clock set back never silences the alerts - only a sound in the last 30 minutes does`() {
        RobotWatchState(context).lastSoundAt = clock + 20 * minute // tocou "no futuro": o relógio voltou
        assertTrue(alerts().raise(RobotAlertKind.DESCONECTADO))
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
        assertEquals("o toque novo vira a referência", clock, RobotWatchState(context).lastSoundAt)
    }

    // ---------- um toque por parada; guarda de 30 min ----------

    @Test fun `rings once per stop and never repeats on a timer`() {
        val alerts = alerts()
        assertTrue(alerts.raise(RobotAlertKind.DESCONECTADO))
        repeat(5) {
            clock += 10 * minute
            assertFalse("o mesmo aviso ativo não toca de novo", alerts.raise(RobotAlertKind.DESCONECTADO))
        }
        assertEquals(1, shadowOf(manager).size())
        assertTrue(alerts.hasActiveAlert())
    }

    @Test fun `after the alert is cleared a new stop rings again`() {
        val alerts = alerts()
        assertTrue(alerts.raise(RobotAlertKind.FALHAS))
        alerts.clear()
        assertFalse(alerts.hasActiveAlert())
        assertNull(posted())
        clock += 31 * minute
        assertTrue(alerts.raise(RobotAlertKind.FALHAS))
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
    }

    @Test fun `second alert with sound less than 30 minutes after the first goes to the silent channel`() {
        val alerts = alerts()
        assertTrue(alerts.raise(RobotAlertKind.FALHAS))
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
        alerts.clear()

        clock += 29 * minute
        assertTrue(alerts.raise(RobotAlertKind.DESCONECTADO))
        val silent = requireNotNull(posted())
        assertEquals("menos de 30 min depois do último toque: sem som", RobotAlerts.CHANNEL_PAUSA, silent.channelId)
        assertEquals("o texto é o mesmo", RobotAlerts.TEXT_DESCONECTADO, silent.bigText())
        alerts.clear()

        clock += 2 * minute // 31 min depois do ÚNICO toque (o silencioso não conta)
        assertTrue(alerts.raise(RobotAlertKind.PERMISSAO))
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
    }

    @Test fun `a new hourly pause is not blocked by a previous one that timed out without being cleared`() {
        val alerts = alerts()
        assertTrue(alerts.raise(RobotAlertKind.PAUSA_HORA, resumeAt = clock + 40 * minute))
        assertFalse("mesma pausa, mesma hora de volta", alerts.raise(RobotAlertKind.PAUSA_HORA, resumeAt = clock + 40 * minute))
        clock += 2 * 60 * minute // a primeira venceu sozinha (setTimeoutAfter) e ninguém limpou o estado
        assertTrue("pausa nova, hora de volta nova", alerts.raise(RobotAlertKind.PAUSA_HORA, resumeAt = clock + 55 * minute))
        assertEquals(55 * minute, requireNotNull(posted()).timeoutAfter)
    }

    @Test fun `PAUSA_HORA never overwrites a higher-priority active alert and still updates for a new hourly pause`() {
        val higherPriority = listOf(
            RobotAlertKind.FALHAS,
            RobotAlertKind.DESCONECTADO,
            RobotAlertKind.PERMISSAO,
            RobotAlertKind.ATIVACAO,
            RobotAlertKind.TESTE_VENCIDO,
            RobotAlertKind.PLANO_VENCIDO,
        )
        var posts = 0
        val counting = RobotAlerts(
            context,
            now = { clock },
            zone = { saoPaulo },
            notifier = { _, _ -> posts++ },
        )
        for (kind in higherPriority) {
            clock += 40 * minute
            posts = 0
            assertTrue("$kind deve ser postado", counting.raise(kind))
            assertFalse(
                "PAUSA_HORA não pode sobrescrever $kind",
                counting.raise(RobotAlertKind.PAUSA_HORA, resumeAt = clock + 40 * minute),
            )
            assertEquals(1, posts)
            assertEquals(kind.name, RobotWatchState(context).activeAlertKind)
            counting.clear()
        }
        val firstResume = clock + 40 * minute
        assertTrue(counting.raise(RobotAlertKind.PAUSA_HORA, resumeAt = firstResume))
        assertEquals(RobotAlertKind.PAUSA_HORA.name, RobotWatchState(context).activeAlertKind)
        assertEquals(firstResume, RobotWatchState(context).activeAlertResumeAt)
        val secondResume = clock + 55 * minute
        assertTrue(counting.raise(RobotAlertKind.PAUSA_HORA, resumeAt = secondResume))
        assertEquals(secondResume, RobotWatchState(context).activeAlertResumeAt)
    }

    @Test fun `license alerts are not overwritten by operational alerts and survive clearIfRunning without license`() {
        val alerts = alerts()
        val settings = MessagingSettings(context)
        val licenseKinds = listOf(
            RobotAlertKind.ATIVACAO to RobotAlerts.TEXT_ATIVACAO,
            RobotAlertKind.TESTE_VENCIDO to RobotAlerts.TEXT_TESTE_VENCIDO,
            RobotAlertKind.PLANO_VENCIDO to RobotAlerts.TEXT_PLANO_VENCIDO,
        )

        for ((licenseKind, expectedText) in licenseKinds) {
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            alerts.clear()
            settings.paused = false
            settings.setListenerConnected(false)
            clock += 40 * minute

            assertTrue("$licenseKind deve ser postado", alerts.raise(licenseKind))
            val originalNotification = requireNotNull(posted())
            val originalPending = requireNotNull(originalNotification.contentIntent)
            val originalIntent = Intent(shadowOf(originalPending).savedIntent)
            val originalRequestCode = shadowOf(originalPending).requestCode
            val originalSoundAt = RobotWatchState(context).lastSoundAt
            assertEquals(clock, originalSoundAt)
            assertEquals(RobotAlerts.CHANNEL_PARADO, originalNotification.channelId)
            assertEquals(expectedText, originalNotification.bigText())
            assertTrue(MainActivity.wantsOpenActivation(originalIntent))
            assertFalse(MainActivity.wantsOpenRoboGuia(originalIntent))

            // Fora da guarda de som de 30 min: se sobrescrito, tocaria e trocaria lastSoundAt/PendingIntent.
            val blockedKinds = if (licenseKind == RobotAlertKind.PLANO_VENCIDO) {
                listOf(RobotAlertKind.PERMISSAO, RobotAlertKind.DESCONECTADO, RobotAlertKind.FALHAS)
            } else {
                listOf(RobotAlertKind.PERMISSAO)
            }
            for (operationalKind in blockedKinds) {
                clock += 40 * minute
                var stillValidCalled = false
                assertFalse(
                    "$operationalKind não pode sobrescrever $licenseKind",
                    alerts.raise(operationalKind) {
                        stillValidCalled = true
                        true
                    },
                )
                assertFalse("stillValid não deve rodar quando barrado por precedência de licença", stillValidCalled)
                val current = requireNotNull(posted())
                assertSame(originalNotification, current)
                assertEquals(expectedText, current.bigText())
                assertEquals(RobotAlerts.CHANNEL_PARADO, current.channelId)
                val currentPending = requireNotNull(current.contentIntent)
                val currentIntent = shadowOf(currentPending).savedIntent
                assertEquals(originalIntent.dataString, currentIntent.dataString)
                assertEquals(originalRequestCode, shadowOf(currentPending).requestCode)
                assertTrue(MainActivity.wantsOpenActivation(currentIntent))
                assertFalse(MainActivity.wantsOpenRoboGuia(currentIntent))
                assertEquals(licenseKind.name, RobotWatchState(context).activeAlertKind)
                assertEquals(originalSoundAt, RobotWatchState(context).lastSoundAt)
            }

            // Volta do ouvinte sem licença não apaga o aviso de licença.
            settings.setListenerConnected(true)
            alerts.clearIfRunning(settings, licensed = false, storedOnly = true)
            val afterReconnect = requireNotNull(posted())
            assertSame(originalNotification, afterReconnect)
            assertEquals(expectedText, afterReconnect.bigText())
            assertEquals(licenseKind.name, RobotWatchState(context).activeAlertKind)
            assertEquals(originalSoundAt, RobotWatchState(context).lastSoundAt)
        }
    }

    @Test fun `operational alerts keep working without license alert, upgrade to license alerts, and resume after clearActivationAlert`() {
        val alerts = alerts()
        val settings = MessagingSettings(context)
        val licenseKinds = listOf(
            RobotAlertKind.ATIVACAO to RobotAlerts.TEXT_ATIVACAO,
            RobotAlertKind.TESTE_VENCIDO to RobotAlerts.TEXT_TESTE_VENCIDO,
            RobotAlertKind.PLANO_VENCIDO to RobotAlerts.TEXT_PLANO_VENCIDO,
        )

        // Sem aviso ativo: PERMISSAO sai e é limpa na volta do ouvinte sem licença.
        assertTrue(alerts.raise(RobotAlertKind.PERMISSAO))
        assertEquals(RobotAlertKind.PERMISSAO.name, RobotWatchState(context).activeAlertKind)
        assertEquals(RobotAlerts.TEXT_PERMISSAO, requireNotNull(posted()).bigText())
        settings.setListenerConnected(true)
        alerts.clearIfRunning(settings, licensed = false, storedOnly = true)
        assertNull("PERMISSAO sem licença ativa sai na volta do ouvinte", posted())
        assertNull(RobotWatchState(context).activeAlertKind)

        // Com PAUSA_HORA: PERMISSAO substitui e é limpa na volta do ouvinte sem licença.
        settings.setListenerConnected(false)
        clock += 40 * minute
        assertTrue(alerts.raise(RobotAlertKind.PAUSA_HORA, resumeAt = clock + 40 * minute))
        assertTrue(alerts.raise(RobotAlertKind.PERMISSAO))
        assertEquals(RobotAlertKind.PERMISSAO.name, RobotWatchState(context).activeAlertKind)
        assertEquals(RobotAlerts.TEXT_PERMISSAO, requireNotNull(posted()).bigText())
        settings.setListenerConnected(true)
        alerts.clearIfRunning(settings, licensed = false, storedOnly = true)
        assertNull("PERMISSAO que substituiu PAUSA_HORA sai na volta do ouvinte", posted())
        assertNull(RobotWatchState(context).activeAlertKind)

        // Upgrade de PERMISSAO e DESCONECTADO para cada aviso de licença continua funcionando (respeitando guarda de 30 min).
        for (operationalKind in listOf(RobotAlertKind.PERMISSAO, RobotAlertKind.DESCONECTADO)) {
            for ((licenseKind, expectedText) in licenseKinds) {
                settings.setListenerConnected(false)
                alerts.clear()
                clock += 40 * minute
                assertTrue(alerts.raise(operationalKind))
                assertTrue("$operationalKind -> $licenseKind deve fazer upgrade", alerts.raise(licenseKind))
                assertEquals(licenseKind.name, RobotWatchState(context).activeAlertKind)
                val upgraded = requireNotNull(posted())
                assertEquals(expectedText, upgraded.bigText())
                assertEquals(RobotAlerts.CHANNEL_PAUSA, upgraded.channelId)
                val upgradedIntent = shadowOf(requireNotNull(upgraded.contentIntent)).savedIntent
                assertTrue(MainActivity.wantsOpenActivation(upgradedIntent))
                assertFalse(MainActivity.wantsOpenRoboGuia(upgradedIntent))
            }
        }

        // Transição entre avisos de licença continua permitida.
        alerts.clear()
        clock += 40 * minute
        assertTrue(alerts.raise(RobotAlertKind.ATIVACAO))
        assertTrue(alerts.raise(RobotAlertKind.PLANO_VENCIDO))
        assertEquals(RobotAlertKind.PLANO_VENCIDO.name, RobotWatchState(context).activeAlertKind)
        assertEquals(RobotAlerts.TEXT_PLANO_VENCIDO, requireNotNull(posted()).bigText())

        // Após clearActivationAlert(), PERMISSAO volta a ser postada normalmente.
        settings.setListenerConnected(false)
        alerts.clearActivationAlert()
        assertNull(posted())
        assertNull(RobotWatchState(context).activeAlertKind)
        clock += 40 * minute
        assertTrue(alerts.raise(RobotAlertKind.PERMISSAO))
        assertEquals(RobotAlertKind.PERMISSAO.name, RobotWatchState(context).activeAlertKind)
        assertEquals(RobotAlerts.TEXT_PERMISSAO, requireNotNull(posted()).bigText())
    }

    @Test(timeout = 30_000) fun `many threads asking for the same alert at once ring exactly once`() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val rang = java.util.concurrent.atomic.AtomicInteger()
        val posts = java.util.concurrent.atomic.AtomicInteger()
        val threads = mutableListOf<Thread>()
        val travadas: List<Thread>
        try {
            repeat(12) {
                threads += Thread {
                    val alerts = RobotAlerts(context, now = { clock }, zone = { saoPaulo }, notifier = { _, _ -> posts.incrementAndGet() })
                    if (!gate.await(5, java.util.concurrent.TimeUnit.SECONDS)) return@Thread
                    if (alerts.raise(RobotAlertKind.DESCONECTADO)) rang.incrementAndGet()
                }.apply {
                    isDaemon = true
                    start()
                }
            }
            gate.countDown()
            threads.forEach { it.join(10_000) }
            travadas = threads.filter { it.isAlive }
        } finally {
            gate.countDown()
            threads.filter { it.isAlive }.forEach { it.interrupt() }
        }
        assertTrue("nenhuma thread deve permanecer viva após join", travadas.isEmpty())
        assertEquals("só uma chamada entregou", 1, rang.get())
        assertEquals("e o sistema recebeu um aviso só", 1, posts.get())
    }

    // ---------- permissão ausente, falha do sistema, robô nunca configurado ----------

    @Test fun `without POST_NOTIFICATIONS on Android 13 plus nothing is posted and nothing breaks`() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val alerts = alerts()
        assertFalse(alerts.canPost())
        for (kind in RobotAlertKind.values()) {
            assertFalse(alerts.raise(kind, resumeAt = clock + 40 * minute))
        }
        assertNull(posted())
        assertFalse("nada ficou marcado como avisado", alerts.hasActiveAlert())
        assertEquals("não gastou a guarda de som", 0L, RobotAlertsLastSound.read(context))

        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue("liberou depois: o próximo aviso sai normalmente", alerts.raise(RobotAlertKind.FALHAS))
    }

    @Test fun `with notifications turned off in the system nothing is posted`() {
        shadowOf(manager).setNotificationsEnabled(false)
        val alerts = alerts()
        assertFalse(alerts.canPost())
        assertFalse(alerts.raise(RobotAlertKind.FALHAS))
        assertNull(posted())
    }

    @Test fun `a SecurityException from the system is swallowed and leaves no stale state`() {
        var attempts = 0
        val throwing = RobotAlerts(context, now = { clock }, zone = { saoPaulo }, notifier = { _, _ ->
            attempts++
            throw SecurityException("sem permissão")
        })
        assertFalse(throwing.raise(RobotAlertKind.FALHAS))
        assertEquals(1, attempts)
        assertFalse(throwing.hasActiveAlert())
        assertEquals(0L, RobotAlertsLastSound.read(context))
        assertTrue("sem estado preso: a próxima tentativa sai", alerts().raise(RobotAlertKind.FALHAS))
    }

    @Test @Config(sdk = [28]) fun `before Android 13 there is no runtime permission to check`() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val alerts = alerts()
        assertTrue(alerts.canPost())
        assertTrue(alerts.raise(RobotAlertKind.FALHAS))
    }

    @Test fun `a robot that was never configured never alerts`() {
        MessagingSettings(context).clearLocalData()
        assertFalse(MessagingSettings(context).operationalEnabled)
        for (kind in RobotAlertKind.values()) {
            assertFalse(alerts().raise(kind, resumeAt = clock + 40 * minute))
        }
        assertNull(posted())
    }

    // ---------- limpar ----------

    @Test fun `clear removes the notification and is harmless when there is none`() {
        val alerts = alerts()
        alerts.clear()
        alerts.raise(RobotAlertKind.PERMISSAO)
        assertNotNull(posted())
        alerts.clear()
        assertNull(posted())
        assertFalse(alerts.hasActiveAlert())
    }

    @Test fun `clearIfRunning clears only when the robot is on and connected`() {
        val settings = MessagingSettings(context)
        try {
            val alerts = alerts()
            alerts.raise(RobotAlertKind.DESCONECTADO)

            settings.paused = true
            settings.setListenerConnected(true)
            alerts.clearIfRunning(settings)
            assertNotNull("pausado: o aviso continua", posted())

            settings.paused = false
            settings.setListenerConnected(false)
            alerts.clearIfRunning(settings)
            assertNotNull("ligado mas desconectado: o aviso continua", posted())

            settings.setListenerConnected(true)
            alerts.clearIfRunning(settings)
            assertNull("ligado e conectado: o robô voltou", posted())
        } finally {
            settings.setListenerConnected(false)
        }
    }

    @Test fun `clearIfRunning with storedOnly avoids hourly pause commit while clearing active and hourly down alerts`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val commitCalls = AtomicInteger(0)
        val spyContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = context.getSharedPreferences(name, mode)
                return object : SharedPreferences by delegate {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = delegate.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { editor.putLong(key, value) }
                            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { editor.putString(key, value) }
                            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { editor.putBoolean(key, value) }
                            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { editor.putInt(key, value) }
                            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { editor.putFloat(key, value) }
                            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }
                            override fun clear(): SharedPreferences.Editor = apply { editor.clear() }
                            override fun remove(key: String?): SharedPreferences.Editor = apply { editor.remove(key) }
                            override fun apply() {
                                editor.apply()
                            }
                            override fun commit(): Boolean {
                                commitCalls.incrementAndGet()
                                return editor.commit()
                            }
                        }
                    }
                }
            }
        }
        var nowMs = clock
        val spySettings = MessagingSettings(spyContext, now = { nowMs })
        val spyAlerts = RobotAlerts(spyContext, now = { nowMs }, zone = { saoPaulo })

        try {
            // 1) Pausa da hora vencida + PAUSA_HORA: mantém o aviso quieto sem commit() e sem liberar a pausa.
            spySettings.pauseForGlobalHourlyLimit()
            spyAlerts.drain(spySettings)
            nowMs += MessagingSettings.HOUR_WINDOW_MS + 60_000L
            spySettings.setListenerConnected(true)
            RobotWatchState(context).recordAlive(clock, force = true)
            commitCalls.set(0)
            spyAlerts.clearIfRunning(spySettings, storedOnly = true)
            assertEquals("storedOnly não pode liberar pausa horária com commit()", 0, commitCalls.get())
            assertEquals(RobotAlertKind.PAUSA_HORA.name, RobotWatchState(context).activeAlertKind)
            assertNotNull(posted())
            assertTrue("pausa vencida continua gravada", prefs.getBoolean("paused", false))
            assertTrue(prefs.getBoolean("op_hourly_limit_paused", false))

            // Mesmo com DESCONECTADO ativo na pausa horária vencida, limpa o aviso de queda sem commit().
            spyAlerts.clear()
            assertTrue(spyAlerts.raise(RobotAlertKind.DESCONECTADO))
            commitCalls.set(0)
            spyAlerts.clearIfRunning(spySettings, storedOnly = true)
            assertEquals(0, commitCalls.get())
            assertNull("aviso de queda sai na pausa da hora sem commit()", posted())
            assertTrue(prefs.getBoolean("paused", false))

            // 2) Pausa manual + DESCONECTADO: mantém aviso sem commit().
            prefs.edit().putBoolean("op_hourly_limit_paused", false).commit()
            assertTrue(spyAlerts.raise(RobotAlertKind.DESCONECTADO))
            commitCalls.set(0)
            spyAlerts.clearIfRunning(spySettings, storedOnly = true)
            assertEquals(0, commitCalls.get())
            assertNotNull("pausa manual mantém aviso", posted())

            // 3) Ativo + DESCONECTADO: limpa aviso sem commit().
            prefs.edit().putBoolean("paused", false).commit()
            commitCalls.set(0)
            spyAlerts.clearIfRunning(spySettings, storedOnly = true)
            assertEquals(0, commitCalls.get())
            assertNull(posted())

            // 4) Controle storedOnly = false: libera pausa da hora vencida em background.
            prefs.edit()
                .putBoolean("paused", true)
                .putBoolean("op_hourly_limit_paused", true)
                .putLong("op_hourly_limit_resume_at", nowMs - 60_000L)
                .commit()
            commitCalls.set(0)
            spyAlerts.clearIfRunning(spySettings, storedOnly = false)
            assertTrue("em background storedOnly=false continua liberando pausa vencida", commitCalls.get() > 0)
            assertFalse(prefs.getBoolean("paused", true))
        } finally {
            spySettings.setListenerConnected(false)
        }
    }

    @Test fun `setPausedByOwner clears the alert both ways but the plain paused setter does not`() {
        val settings = MessagingSettings(context)
        val alerts = alerts()
        alerts.raise(RobotAlertKind.FALHAS)
        settings.paused = true // pausa de segurança passa por aqui: NÃO limpa
        assertNotNull(posted())
        settings.paused = false
        assertNotNull("o setter puro nunca limpa", posted())

        settings.setPausedByOwner(context, false)
        assertNull("a dona ligou de novo", posted())

        clock += 31 * minute
        alerts.raise(RobotAlertKind.FALHAS)
        settings.setPausedByOwner(context, true)
        assertNull("a dona pausou", posted())
    }

    // ---------- avisos ligados? (RobotStatus.alertsEnabled) ----------

    @Test fun `alerts are enabled only with permission, notifications on and the loud channel not blocked`() {
        assertTrue(RobotAlerts.areAlertsEnabled(context))

        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(RobotAlerts.areAlertsEnabled(context))
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(RobotAlerts.areAlertsEnabled(context))
        shadowOf(manager).setNotificationsEnabled(true)

        manager.createNotificationChannel(NotificationChannel("robo_parado", "Robô parou", NotificationManager.IMPORTANCE_NONE))
        assertFalse("canal principal bloqueado pela dona", RobotAlerts.areAlertsEnabled(context))
    }
}

/** Lê o carimbo do último toque com som direto das preferências (o teste não depende de como a classe o guarda por dentro). */
private object RobotAlertsLastSound {
    fun read(context: Context): Long =
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).getLong("alert_last_sound_at", 0L)
}
