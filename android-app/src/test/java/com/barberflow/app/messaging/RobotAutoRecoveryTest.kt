package com.barberflow.app.messaging

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RobotAutoRecoveryTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)

    @Before
    fun reset() {
        prefs.edit().clear().commit()
    }

    @Test
    fun `three consecutive replaced notification races keep robot active without counting or resetting failures`() {
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }

        repeat(3) {
            settings.recordOperationalResult(SendResult.Unavailable("Notificação substituída"))
        }
        assertFalse("Corrida de notificação substituída nunca pode pausar o robô", settings.paused)
        assertEquals(0, prefs.getInt("op_failures", 0))

        // Todas as razões de corrida conhecidas também não incrementam falhas nem pausam.
        val allRaceReasons = listOf(
            "Notificação substituída",
            "Notificação atualizada",
            "Notificação indisponível",
            "Evento fora do prazo",
            "Evento indisponível",
            "Automação pausada",
            "Vínculo ou autorização alterados",
            "Conversa não vinculada",
        )
        for (reason in allRaceReasons) {
            repeat(3) {
                settings.recordOperationalResult(SendResult.Unavailable(reason))
            }
        }
        assertFalse(settings.paused)
        assertEquals(0, prefs.getInt("op_failures", 0))

        // Corrida entre falhas estruturais não soma nem zera o contador já acumulado.
        repeat(2) {
            settings.recordOperationalResult(SendResult.Unavailable("Sem ação de resposta"))
        }
        assertEquals(2, prefs.getInt("op_failures", 0))
        assertFalse(settings.paused)

        repeat(3) {
            settings.recordOperationalResult(SendResult.Unavailable("Notificação substituída"))
        }
        assertEquals(2, prefs.getInt("op_failures", 0))
        assertFalse(settings.paused)

        settings.recordOperationalResult(SendResult.Unavailable("Sem ação de resposta"))
        assertEquals(3, prefs.getInt("op_failures", 0))
        assertTrue(settings.paused)
    }

    @Test
    fun `three structural unavailable replies still pause robot for protection`() {
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }

        repeat(2) {
            settings.recordOperationalResult(SendResult.Unavailable("Sem ação de resposta"))
        }
        assertFalse(settings.paused)
        assertEquals(2, prefs.getInt("op_failures", 0))

        settings.recordOperationalResult(SendResult.Unavailable("Sem ação de resposta"))
        assertTrue("Três falhas estruturais seguidas devem pausar o robô", settings.paused)
        assertEquals(3, prefs.getInt("op_failures", 0))
        assertEquals(MessagingSettings.FAILURE_PAUSE_DIAGNOSTIC, settings.lastDiagnostic)

        // Demais razões estruturais e SendResult.Failed também seguem contando.
        settings.paused = false
        settings.recordOperationalResult(SendResult.Unavailable("Sem ação de resposta compatível"))
        settings.recordOperationalResult(SendResult.Unavailable("Notificação sem identidade verificável"))
        assertFalse(settings.paused)
        assertEquals(2, prefs.getInt("op_failures", 0))

        settings.recordOperationalResult(SendResult.Failed("A ação de resposta expirou"))
        assertTrue(settings.paused)
        assertEquals(3, prefs.getInt("op_failures", 0))
    }

    @Test
    fun `global hourly limit pauses on 301st claim and automatically recovers after one hour`() {
        var clock = 1_700_000_000_000L
        val base = clock
        val settings = MessagingSettings(context, now = { clock }).apply {
            operationalEnabled = true
            paused = false
        }

        repeat(MessagingSettings.MAX_HOURLY_REPLIES) { index ->
            clock = base + index
            val chat = "chat-${index / 10}"
            assertEquals(
                "claim $index deve ser permitido",
                OperationalQuotaResult.ALLOWED,
                settings.claimOperationalReplyOutcome(chat, clock),
            )
        }
        assertFalse(settings.paused)

        clock = base + MessagingSettings.MAX_HOURLY_REPLIES
        assertEquals(
            OperationalQuotaResult.GLOBAL_HOURLY_LIMIT,
            settings.claimOperationalReplyOutcome("chat-extra", clock),
        )
        assertTrue(settings.paused)
        assertEquals(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC, settings.lastDiagnostic)

        // 1ms antes do fim da janela de 1 hora: continua pausado.
        clock = base + MessagingSettings.HOUR_WINDOW_MS - 1L
        assertTrue(settings.paused)

        // Avança além de 1h + 1ms: libera sozinho, zera janela/contagem e permite novo claim.
        clock = base + MessagingSettings.HOUR_WINDOW_MS + 1L
        assertFalse("Robô deve voltar sozinho quando a janela de 1 hora terminar", settings.paused)
        assertEquals("Limite da hora terminou; robô voltou a responder.", settings.lastDiagnostic)
        assertFalse(prefs.contains("op_hourly_limit_paused"))
        assertEquals(0, prefs.getInt("op_hour_count", 0))
        assertEquals(-1L, prefs.getLong("op_hour_window", -1L))
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("chat-extra", clock),
        )
    }

    @Test
    fun `hourly pause set with the clock ahead is released soon after the clock goes back, not held for the whole difference`() {
        val real = 1_700_000_000_000L
        var clock = real + 24 * MessagingSettings.HOUR_WINDOW_MS // celular com a data 24 h adiantada
        val settings = MessagingSettings(context, now = { clock }).apply {
            operationalEnabled = true
            paused = false
        }
        settings.pauseForGlobalHourlyLimit() // volta às (real + 25 h)
        assertTrue(settings.paused)

        clock = real + 5 * 60_000L // a rede acertou o relógio: o aviso "volta às HH:mm" já some em 1 h de verdade
        assertFalse("relógio recuou mais de 1 h: a pausa não pode durar 25 h", settings.paused)
        assertFalse(prefs.contains("op_hourly_limit_paused"))
        assertEquals(0, prefs.getInt("op_hour_count", 0))
    }

    @Test
    fun `hourly pause survives a small clock step back and still ends exactly when its hour is over`() {
        val base = 1_700_000_000_000L
        var clock = base
        val settings = MessagingSettings(context, now = { clock }).apply {
            operationalEnabled = true
            paused = false
        }
        settings.pauseForGlobalHourlyLimit() // volta às base + 1 h

        clock = base - 2 * 60_000L // ajuste de 2 min da rede: não é recuo que libere o limite
        assertTrue(settings.paused)
        clock = base + MessagingSettings.HOUR_WINDOW_MS - 1L
        assertTrue(settings.paused)
        clock = base + MessagingSettings.HOUR_WINDOW_MS
        assertFalse(settings.paused)
    }

    @Test
    fun `legacy install paused only with hourly limit diagnostic stays paused because it may be a manual pause`() {
        var clock = 1_700_000_000_000L
        val windowStart = clock
        assertTrue(
            prefs.edit()
                .putBoolean("operational", true)
                .putBoolean("paused", true)
                .putString("diagnostic", MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC)
                .putLong("op_hour_window", windowStart)
                .putInt("op_hour_count", MessagingSettings.MAX_HOURLY_REPLIES)
                .commit(),
        )
        val settings = MessagingSettings(context, now = { clock })

        // 0.5.x: dona religou (chave apagada, texto ficou), depois pausou de novo -> estado identico ao legado.
        clock = windowStart + 2 * MessagingSettings.HOUR_WINDOW_MS
        assertTrue("pausa sem a marca de limite horario nunca volta sozinha", settings.paused)
        assertEquals(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC, settings.lastDiagnostic)
    }

    @Test
    fun `manual pause by owner stays paused after two hours`() {
        var clock = 1_700_000_000_000L
        val settings = MessagingSettings(context, now = { clock }).apply {
            operationalEnabled = true
            paused = false
        }

        // Mesmo com janela horária já iniciada, pausa manual nunca é liberada sozinha.
        assertEquals(OperationalQuotaResult.ALLOWED, settings.claimOperationalReplyOutcome("chat-1", clock))
        settings.paused = true
        assertTrue(settings.paused)

        clock += 2 * MessagingSettings.HOUR_WINDOW_MS
        assertTrue("Pausa manual da dona nunca pode ser liberada sozinha", settings.paused)

        // Mesmo depois de religar de uma pausa horária (com texto antigo ainda no diagnostic) e pausar manualmente.
        settings.paused = false
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.paused)
        settings.paused = false
        settings.paused = true

        clock += 2 * MessagingSettings.HOUR_WINDOW_MS
        assertTrue("Pausa manual após pausa horária anterior nunca pode ser liberada sozinha", settings.paused)
    }

    @Test
    fun `hourly limit landing after a manual pause never turns it into a self resuming pause`() {
        var clock = 1_700_000_000_000L
        val settings = MessagingSettings(context, now = { clock }).apply {
            operationalEnabled = true
            paused = false
        }
        repeat(MessagingSettings.MAX_HOURLY_REPLIES) { index ->
            assertEquals(OperationalQuotaResult.ALLOWED, settings.claimOperationalReplyOutcome("chat-$index", clock))
        }

        // A dona aperta Pausar enquanto uma resposta ja estava em andamento (paused lido fora do lock).
        settings.paused = true
        assertEquals(
            OperationalQuotaResult.GLOBAL_HOURLY_LIMIT,
            settings.claimOperationalReplyOutcome("chat-301", clock),
        )
        settings.pauseForGlobalHourlyLimit()

        clock += 2 * MessagingSettings.HOUR_WINDOW_MS
        assertTrue("pausa da dona nunca vira pausa que volta sozinha", settings.paused)
        assertFalse(settings.lastDiagnostic == MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC)
    }

    @Test
    fun `failure pause stays paused after two hours`() {
        var clock = 1_700_000_000_000L
        val settings = MessagingSettings(context, now = { clock }).apply {
            operationalEnabled = true
            paused = false
        }

        assertEquals(OperationalQuotaResult.ALLOWED, settings.claimOperationalReplyOutcome("chat-1", clock))
        repeat(3) {
            settings.recordOperationalResult(SendResult.Failed("erro-$it"))
        }
        assertTrue(settings.paused)
        assertEquals(MessagingSettings.FAILURE_PAUSE_DIAGNOSTIC, settings.lastDiagnostic)

        clock += 2 * MessagingSettings.HOUR_WINDOW_MS
        assertTrue("Pausa por falhas nunca pode ser liberada sozinha", settings.paused)
        assertEquals(MessagingSettings.FAILURE_PAUSE_DIAGNOSTIC, settings.lastDiagnostic)
    }
}
