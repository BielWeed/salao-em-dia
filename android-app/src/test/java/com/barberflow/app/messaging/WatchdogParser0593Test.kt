package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.ServiceCompat
import com.barberflow.app.activation.ActivationRuntime
import java.security.MessageDigest
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchdogParser0593Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalLicense = robotLicenseProvider
    private val originalLicenseRound = RobotWatchdog.licenseRoundRunner
    private val originalForeground = RoboLigadoService.foregroundStarter
    private val originalServiceBackground = RoboLigadoService.background
    private val originalStopper = RoboLigadoService.stopper
    private val starts = mutableListOf<Intent>()

    private val self get() = person("Loja", "self")
    private val peer get() = person("Cliente", "peer")

    private fun person(name: String, key: String? = null, uri: String? = null): Person =
        Person.Builder().setName(name).setKey(key).setUri(uri).build()

    private fun message(body: String, at: Long, sender: Person? = peer): Notification.MessagingStyle.Message =
        Notification.MessagingStyle.Message(body, at, sender)

    private fun notification(
        messages: List<Notification.MessagingStyle.Message>,
        shortcut: String? = "chat",
        user: Person = self,
    ): Notification {
        val style = Notification.MessagingStyle(user).setGroupConversation(false)
        messages.forEach { style.addMessage(it) }
        return Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
    }

    private fun parse(value: Notification): OperationalBatch? =
        OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, value)

    private fun sha256Hex(vararg values: String): String {
        val encoded = values.joinToString("") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256")
            .digest(encoded.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    @Before fun setUp() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).edit().clear().commit()
        starts.clear()
        KeepAlive.resetPendingForTest()
        RobotAlerts.resetBootAlertClearedForTest()
        MessagingSettings(context).apply {
            setListenerConnected(true)
            operationalEnabled = true
            paused = false
        }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, intent -> starts += intent }
        robotLicenseProvider = { true }
        RobotWatchdog.licenseRoundRunner = { null }
        RoboLigadoService.background = { it.run() }
        RoboLigadoService.foregroundStarter = { svc, id, notification, type ->
            ServiceCompat.startForeground(svc, id, notification, type)
        }
        RoboLigadoService.stopper = { svc, id -> svc.stopSelfResult(id) }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun tearDown() {
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        robotLicenseProvider = originalLicense
        RobotWatchdog.licenseRoundRunner = originalLicenseRound
        RoboLigadoService.foregroundStarter = originalForeground
        RoboLigadoService.background = originalServiceBackground
        RoboLigadoService.stopper = originalStopper
        KeepAlive.resetPendingForTest()
        RobotWatchdog.cancel(context)
        ActivationRuntime.resetForTest()
        notifications.cancelAll()
        MessagingSettings(context).setListenerConnected(false)
    }

    @Test fun `onClockChanged skips KeepAlive start when keepAlivePermanentFailure is true and clears keepAliveStartRefused`() {
        val state = RobotWatchState(context)
        state.keepAlivePermanentFailure = true
        state.keepAliveStartRefused = true

        RobotWatchdog.onClockChanged(context)

        assertTrue("falha permanente impede KeepAlive.start em onClockChanged", starts.isEmpty())
        assertFalse("falha permanente limpa keepAliveStartRefused", state.keepAliveStartRefused)
        assertTrue("falha permanente permanece registrada", state.keepAlivePermanentFailure)

        // Controle: sem falha permanente, mudança de hora volta a tentar KeepAlive.start.
        state.keepAlivePermanentFailure = false
        state.keepAliveStartRefused = true

        RobotWatchdog.onClockChanged(context)

        assertEquals(1, starts.size)
        assertFalse(state.keepAliveStartRefused)
    }

    @Test fun `onClockChanged with keepAlivePermanentFailure and lost license still runs expiration flow`() {
        val state = RobotWatchState(context)
        state.keepAlivePermanentFailure = true
        state.keepAliveStartRefused = true
        robotLicenseProvider = { false }

        RobotWatchdog.onClockChanged(context)

        assertTrue("sem licença não tenta iniciar KeepAlive", starts.isEmpty())
        assertTrue("marca parada por licença", state.keepAliveStoppedForLicense)
        assertFalse("fluxo de licença limpa keepAliveStartRefused", state.keepAliveStartRefused)
        assertEquals(RobotAlertKind.ATIVACAO.name, state.activeAlertKind)
        assertTrue("preserva falha permanente até atualização ou sucesso real", state.keepAlivePermanentFailure)
    }

    @Test fun `recordForegroundSuccess clears keepAliveStartRefused alongside failure diagnosis and permanent failure`() {
        val state = RobotWatchState(context)
        state.keepAliveStartRefused = true
        state.keepAlivePermanentFailure = true
        state.recordKeepAliveFailure("IllegalStateException")

        KeepAlive.recordForegroundSuccess(context)

        assertFalse("sucesso real em foreground limpa keepAliveStartRefused", state.keepAliveStartRefused)
        assertFalse("sucesso real em foreground limpa keepAlivePermanentFailure", state.keepAlivePermanentFailure)
        assertNull(state.keepAliveFailure)
        assertEquals(0L, state.keepAliveFailureAt)

        // Caminho real de RoboLigadoService.onStartCommand (ex.: START_STICKY entrando em foreground com recusa prévia).
        state.keepAliveStartRefused = true
        val service = Robolectric.buildService(RoboLigadoService::class.java).create().get()
        val result = service.onStartCommand(Intent(), 0, 1)
        assertEquals(Service.START_STICKY, result)
        assertFalse(state.keepAliveStartRefused)
    }

    @Test fun `recordForegroundRefusal after foreground success marks retryable refusal and clears it on permanent failure`() {
        val state = RobotWatchState(context)
        state.keepAliveStartRefused = true
        KeepAlive.recordForegroundSuccess(context)
        assertFalse(state.keepAliveStartRefused)

        KeepAlive.recordForegroundRefusal(context, "IllegalStateException", markRefused = true, permanentFailure = false)
        assertTrue(state.keepAliveStartRefused)
        assertFalse(state.keepAlivePermanentFailure)

        KeepAlive.recordForegroundRefusal(context, "SecurityException", markRefused = false, permanentFailure = true)
        assertFalse(state.keepAliveStartRefused)
        assertTrue(state.keepAlivePermanentFailure)
    }

    @Test fun `parser ignores FE0F and ZWSP-FE0F only bodies and names while preserving visible emojis`() {
        val invisibleVariations = listOf("\uFE0F", "\u200B\uFE0F", "\u00A0\uFE0F\u202F", "\u200B\u0007\uFE0F")
        invisibleVariations.forEachIndexed { idx, body ->
            assertNull("cliente só com '$body' deve ser ignorado", parse(notification(listOf(message(body, 1000L + idx, peer)))))
            assertNull("fala própria só com '$body' deve falhar fechado", parse(notification(listOf(message(body, 1100L + idx, self)))))
            val namedPeer = requireNotNull(parse(notification(listOf(message("oi", 1200L + idx, person(body, "peer-$idx"))))))
            assertEquals("nome só com '$body' deve virar Conversa", "Conversa", namedPeer.displayLabel)
            assertNull(
                "remetente anônimo só com '$body' deve ser recusado",
                parse(notification(listOf(message("oi", 1300L + idx, person(body))), user = person("Você"))),
            )
        }

        // No meio do lote do cliente, `\uFE0F` e `\u200B\uFE0F` são ignorados sem derrubar mensagens válidas.
        val mixed = requireNotNull(
            parse(
                notification(
                    listOf(
                        message("oi", 2000L, peer),
                        message("\uFE0F", 2001L, peer),
                        message("\u200B\uFE0F", 2002L, peer),
                        message("1", 2003L, peer),
                    ),
                ),
            ),
        )
        assertEquals(listOf("oi", "1"), mixed.events.map { it.body })

        // Fala própria só com `\u200B\uFE0F` junto de cliente válido falha fechado.
        assertNull(parse(notification(listOf(message("\u200B\uFE0F", 2100L, self), message("oi", 2101L, peer)))))

        // Anexo real com legenda só de `\u200B\uFE0F` cai no mime type.
        val mediaWithVariation = message("\u200B\uFE0F", 2200L, peer)
            .setData("image/jpeg", Uri.parse("content://com.whatsapp.w4b/media/55"))
        val mediaEvent = requireNotNull(parse(notification(listOf(mediaWithVariation)))).events.single()
        assertEquals("image/jpeg", mediaEvent.body)
        assertTrue(mediaEvent.media)
        assertFalse(mediaEvent.mediaFromBodyOnly)

        // Emojis visíveis com seletor de variação preservam o rawBody e seguem como texto.
        for ((idx, emoji) in listOf("😀✂️", "1️⃣").withIndex()) {
            val event = requireNotNull(parse(notification(listOf(message(emoji, 2300L + idx, peer))))).events.single()
            assertEquals(emoji, event.body)
            assertFalse(event.media)
        }
    }

    @Test fun `parser flags media and deleted markers surrounded by NBSP space chars control chars or FE0F`() {
        val nonText = listOf(
            "\u00A0📷 Foto\u00A0",
            "\u2007GIF\u202F",
            "\u00A0Mensagem apagada\u00A0",
            "\u00A0Esta mensagem foi apagada.\u00A0",
            "\u0007\u00A0\uFE0F🚫\u00A0",
            "\u00A0\u200BReagiu com 👍 a uma foto\u202F",
        )
        nonText.forEachIndexed { idx, body ->
            val event = requireNotNull(parse(notification(listOf(message(body, 3000L + idx, peer))))).events.single()
            assertTrue("Esperava media=true para '$body'", event.media)
            assertTrue("Esperava mediaFromBodyOnly=true para '$body'", event.mediaFromBodyOnly)
        }

        val typed = requireNotNull(parse(notification(listOf(message("\u00A0\uFE0F🚫 hoje não consigo ir\u00A0", 3100L, peer))))).events.single()
        assertFalse("recado do cliente cercado por NBSP/FE0F continua sendo texto", typed.media)
        assertFalse(typed.mediaFromBodyOnly)
    }

    @Test fun `parser SHA-256 identityHash and eventKey produce lowercase hex identical to ROOT formatter across locales`() {
        val expectedConversation = "wa:" + sha256Hex("com.whatsapp.w4b", "7", "SHORTCUT", "chat")
        val expectedEventKey = sha256Hex(expectedConversation, "1000", "false", "oi")
        val previous = Locale.getDefault()
        try {
            for (tag in listOf("tr-TR", "ar-EG-u-nu-arab", "pt-BR")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                val batch = requireNotNull(parse(notification(listOf(message("oi", 1000L, peer)))))
                assertEquals("identityHash em $tag", expectedConversation, batch.identityHash)
                assertEquals("eventKey em $tag", expectedEventKey, batch.events.single().eventKey)
                assertTrue(batch.identityHash.matches(Regex("^wa:[0-9a-f]{64}$")))
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test(timeout = 30_000) fun `RobotDiary report keeps metrics and events consistent under concurrent writes`() {
        val diary = RobotDiary(context, now = { 3_600_000L })
        val started = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val writerError = AtomicReference<Throwable?>(null)
        val replyRegex = Regex("""^Respostas medidas: (\d+); média ([^;]+); maior ([^;]+); até 30 s (\d+), até 2 min (\d+), até 10 min (\d+), mais (\d+)$""")
        val tickRegex = Regex("""^Vigia: (\d+) rodadas?; (\d+) sem ouvinte; maior atraso (.+)$""")
        val bucketRegex = Regex("""^Balde do Android: agora ([^;]+)(?:; rodadas: ativo (\d+))?$""")

        val writer = Thread({
            try {
                started.countDown()
                repeat(200) {
                    diary.recordReply(5_000L)
                    diary.recordTick(lateMs = 6 * 60_000L, bucket = 10, batteryFree = true, listenerUp = true)
                }
            } catch (error: Throwable) {
                writerError.set(error)
            } finally {
                finished.set(true)
            }
        }, "diary-writer-test").apply { isDaemon = true }
        writer.start()
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            var checks = 0
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while ((!finished.get() || checks < 20) && System.nanoTime() < deadline) {
                val lines = diary.report(null, ZoneId.of("UTC"))
                assertFalse("report nunca deve cair em indisponível", lines.contains("Diário indisponível"))
                val replyMatch = requireNotNull(replyRegex.matchEntire(lines[0])) { "linha de respostas inválida: ${lines[0]}" }
                val replies = replyMatch.groupValues[1].toInt()
                val avg = replyMatch.groupValues[2]
                val max = replyMatch.groupValues[3]
                val upTo30s = replyMatch.groupValues[4].toInt()
                assertEquals("count deve bater com a banda <=30s no mesmo snapshot", replies, upTo30s)
                assertEquals(0, replyMatch.groupValues[5].toInt())
                assertEquals(0, replyMatch.groupValues[6].toInt())
                assertEquals(0, replyMatch.groupValues[7].toInt())
                if (replies > 0) {
                    assertEquals("5 s", avg)
                    assertEquals("5 s", max)
                }

                val tickMatch = requireNotNull(tickRegex.matchEntire(lines[1])) { "linha do vigia inválida: ${lines[1]}" }
                val ticks = tickMatch.groupValues[1].toInt()
                val expectedPrefix = if (ticks == 1) "Vigia: 1 rodada;" else "Vigia: $ticks rodadas;"
                assertTrue("pluralização incorreta em '${lines[1]}'", lines[1].startsWith(expectedPrefix))
                assertEquals(0, tickMatch.groupValues[2].toInt())
                if (ticks > 0) {
                    assertEquals("6 min", tickMatch.groupValues[3])
                }

                val bucketMatch = requireNotNull(bucketRegex.matchEntire(lines[2])) { "linha de balde inválida: ${lines[2]}" }
                if (ticks > 0) {
                    assertEquals("ativo", bucketMatch.groupValues[1])
                    assertEquals(ticks, bucketMatch.groupValues[2].toInt())
                    assertEquals("Bateria: liberada", lines[3])
                    assertTrue("eventos devem acompanhar ticks no mesmo snapshot", lines.size > 4)
                } else {
                    assertEquals("não medido", bucketMatch.groupValues[1])
                    assertEquals("Bateria: não medida", lines[3])
                }
                checks++
            }
        } finally {
            writer.join(5_000L)
        }
        assertTrue("writer deve concluir dentro do prazo", finished.get())
        assertFalse("thread gravadora não deve ficar viva", writer.isAlive)
        assertNull("erro inesperado na thread gravadora", writerError.get())
        assertTrue(diary.report(null, ZoneId.of("UTC"))[0].startsWith("Respostas medidas: 200; média 5 s; maior 5 s; até 30 s 200,"))
    }

    @Test fun `RobotDiary report formats timestamps with ASCII digits under non-Latin default locale`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"))
            val diary = RobotDiary(context, now = { 3_600_000L })
            diary.recordOutage(from = 3_600_000L - 720_000L, durationMs = 720_000L)
            val line = diary.report(null, ZoneId.of("UTC")).last()
            assertEquals("01/01 01:00:00 ouvinte voltou após 12 min sem sinal (desde 01/01 00:48:00)", line)
        } finally {
            Locale.setDefault(previous)
        }
    }
}
