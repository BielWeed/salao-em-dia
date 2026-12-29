package com.barberflow.app.messaging

import android.content.Context
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MessagingSafetyTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { context.getSharedPreferences("messaging_safety", 0).edit().clear().commit() }
    private fun event(id: String = "event", chat: String = "chat", body: String = "teste salão em dia") = IncomingMessage(id, chat, "Cliente", body, 1000)

    @Test fun `default paused and consent disabled`() {
        val settings = MessagingSettings(context)
        assertTrue(settings.paused)
        assertFalse(settings.testRepliesEnabled)
        assertFalse(settings.operationalEnabled)
    }

    @Test fun `switching modes pauses and disables the previous consent`() {
        val settings = enabled()
        settings.operationalEnabled = true
        assertTrue(settings.paused)
        assertFalse(settings.testRepliesEnabled)
        settings.paused = false
        settings.testRepliesEnabled = true
        assertTrue(settings.paused)
        assertFalse(settings.operationalEnabled)
        settings.clearLocalData()
        assertFalse(settings.operationalEnabled)
    }
    @Test fun `operational rate limit persists across instances and isolates conversations`() {
        val settings = MessagingSettings(context)
        repeat(12) { assertTrue(settings.claimOperationalReply("chat", 1000L + it)) }
        assertFalse(MessagingSettings(context).claimOperationalReply("chat", 2000))
        assertTrue(settings.claimOperationalReply("other", 2000))
        assertFalse(settings.claimOperationalReply("chat", 999))
        assertTrue(settings.claimOperationalReply("chat", 61000))
    }
    @Test(timeout = 30_000) fun `global hourly cap pauses automation with safety diagnostic and resets after one hour`() {
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        val base = 10_000L
        assertEquals(300, MessagingSettings.MAX_HOURLY_REPLIES)
        repeat(MessagingSettings.MAX_HOURLY_REPLIES) { index ->
            val chat = "chat-${index / 10}"
            assertTrue("claim $index should succeed", settings.claimOperationalReply(chat, base + index))
        }
        assertFalse(settings.paused)
        assertFalse(settings.claimOperationalReply("chat-extra", base + MessagingSettings.MAX_HOURLY_REPLIES))
        assertTrue("Global hourly cap must pause automation", settings.paused)
        assertEquals("Muitas respostas em pouco tempo; robô pausado por segurança.", settings.lastDiagnostic)
        settings.recordOperationalResult(SendResult.Unavailable("Vínculo ou autorização alterados"))
        assertEquals("Muitas respostas em pouco tempo; robô pausado por segurança.", settings.lastDiagnostic)
        settings.paused = false
        assertTrue(settings.claimOperationalReply("chat-extra", base + 3_600_000L))
    }
    @Test(timeout = 30_000) fun `hourly window resets to now when clock moves backwards`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        assertTrue(
            prefs.edit()
                .putLong("op_hour_window", 500_000L)
                .putInt("op_hour_count", MessagingSettings.MAX_HOURLY_REPLIES)
                .commit(),
        )
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }

        val now = 10_000L
        assertTrue("Relógio voltando deve abrir janela nova em now", settings.claimOperationalReply("chat-back", now))
        assertFalse(settings.paused)
        assertEquals(now, prefs.getLong("op_hour_window", -1L))
        assertEquals(1, prefs.getInt("op_hour_count", -1))

        repeat(MessagingSettings.MAX_HOURLY_REPLIES - 1) { index ->
            assertTrue("claim ${index + 1} na janela nova deve passar", settings.claimOperationalReply("chat-n-${index / 10}", now + 1 + index))
        }
        assertFalse(settings.claimOperationalReply("chat-over", now + MessagingSettings.MAX_HOURLY_REPLIES))
        assertTrue(settings.paused)
        settings.paused = false
        assertTrue(settings.claimOperationalReply("chat-after-hour", now + 3_600_000L))
        assertEquals(now + 3_600_000L, prefs.getLong("op_hour_window", -1L))
    }
    @Test(timeout = 30_000) fun `per conversation hourly cap blocks only that conversation without global pause and resets on resume or after one hour`() {
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        val base = 10_000L
        // 45 replies in 5 minutes (at most 10 per minute: below 12/min, hits 45/h per conversation).
        assertEquals(45, MessagingSettings.MAX_CONVERSATION_HOURLY_REPLIES)
        for (n in 0 until MessagingSettings.MAX_CONVERSATION_HOURLY_REPLIES) {
            val at = base + (n / 10) * 60_000L + n % 10
            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.claimOperationalReplyOutcome("busy", at, generation = 1L),
            )
        }
        val afterLimit = base + 300_000L
        assertEquals(
            OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT,
            settings.checkOperationalQuota("busy", afterLimit, generation = 1L),
        )
        assertEquals(
            OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT,
            settings.claimOperationalReplyOutcome("busy", afterLimit, generation = 1L),
        )
        assertFalse("Per-conversation cap must never pause the robot globally", settings.paused)
        assertEquals(MessagingSettings.CONVERSATION_HOURLY_PAUSE_REASON, settings.conversationPauseReason("busy"))
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("other", afterLimit, generation = 1L),
        )

        // Operator resume advances automationSince (generation) and clears only that conversation's quota.
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.checkOperationalQuota("busy", afterLimit + 1_000L, generation = 2L),
        )
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("busy", afterLimit + 1_000L, generation = 2L),
        )
        assertNull(settings.conversationPauseReason("busy"))

        // Without generation bump, per-conversation hourly cap naturally resets after 1 hour.
        for (n in 0 until MessagingSettings.MAX_CONVERSATION_HOURLY_REPLIES) {
            val at = base + (n / 10) * 60_000L + n % 10
            assertEquals(OperationalQuotaResult.ALLOWED, settings.claimOperationalReplyOutcome("slow", at))
        }
        assertEquals(OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT, settings.checkOperationalQuota("slow", afterLimit))
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("slow", base + MessagingSettings.HOUR_WINDOW_MS),
        )
    }
    @Test(timeout = 30_000) fun `quota unavailable results never increment operational failures or pause robot`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        val reasons = listOf(
            MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON,
            MessagingSettings.CONVERSATION_HOURLY_PAUSE_REASON,
            MessagingSettings.RATE_LIMIT_UNAVAILABLE_REASON,
        )
        repeat(5) {
            for (reason in reasons) {
                settings.recordOperationalResult(SendResult.Unavailable(reason))
            }
        }
        assertFalse("Rate-limit unavailability must never trigger global pause", settings.paused)
        assertEquals(0, prefs.getInt("op_failures", 0))
    }

    @Test(timeout = 30_000) fun `per conversation quota recovers after ahead clock is corrected with or without generation reset`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        val realNow = 10_000_000L
        val ahead = realNow + 86_400_000L

        // Parte 1: conversa respondeu com relógio adiantado; após corrigir o relógio e acionar resume/relink/unblock/separate,
        // nextGeneration puxa automationSince de volta para realNow (< storedGen) e a cota por conversa precisa destravar.
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("chat-resume", ahead, generation = ahead),
        )
        val pulledBackGen = nextGeneration(current = ahead, now = realNow)
        assertEquals(realNow, pulledBackGen)
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.checkOperationalQuota("chat-resume", realNow + 5_000L, generation = pulledBackGen),
        )
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("chat-resume", realNow + 5_000L, generation = pulledBackGen),
        )
        val resumeDigest = NotificationParser.digest("chat-resume")
        assertEquals(realNow + 5_000L, prefs.getLong("op_window_$resumeDigest", -1L))
        assertEquals(pulledBackGen, prefs.getLong("op_chat_gen_$resumeDigest", -1L))

        // Parte 2: mesmo sem trocar geração, relógio corrigido > FUTURE_GENERATION_TOLERANCE_MS reabre a janela de minuto em now.
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("chat-clock", ahead, generation = 1L),
        )
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.checkOperationalQuota("chat-clock", realNow + 5_000L, generation = 1L),
        )
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("chat-clock", realNow + 5_000L, generation = 1L),
        )
        // Pequeno recuo dentro da tolerância continua rejeitado.
        assertEquals(
            OperationalQuotaResult.REJECTED,
            settings.checkOperationalQuota("chat-clock", realNow + 4_999L, generation = 1L),
        )
    }

    @Test(timeout = 30_000) fun `diagnostic writes do not overwrite hourly limit pause or break unavailable failure protection`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.paused)
        assertEquals(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC, settings.lastDiagnostic)

        settings.diagnostic("Notificação sem metadados seguros; nenhum agendamento processado.")
        assertEquals(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC, settings.lastDiagnostic)

        settings.recordOperationalResult(SendResult.Unavailable("Vínculo ou autorização alterados"))
        assertEquals(0, prefs.getInt("op_failures", 0))
        assertEquals(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC, settings.lastDiagnostic)

        // Depois que o operador despausa o robô, diagnóstico e contabilização de falhas voltam ao normal.
        settings.paused = false
        settings.diagnostic("Robô retomado.")
        assertEquals("Robô retomado.", settings.lastDiagnostic)
        settings.recordOperationalResult(SendResult.Unavailable("Sem ação de resposta"))
        assertEquals(1, prefs.getInt("op_failures", 0))
    }
    @Test fun `resuming after three failures needs three new failures to pause again`() {
        val settings = enabled()
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("internal detail")) }
        assertTrue(settings.paused)
        settings.paused = false
        settings.recordOperationalResult(SendResult.Failed("internal detail"))
        assertFalse("uma falha logo depois de religar nao pode pausar o robo de novo", settings.paused)
        repeat(2) { settings.recordOperationalResult(SendResult.Failed("internal detail")) }
        assertTrue(settings.paused)
    }

    @Test fun `three operational failures protect diagnostic from subsequent paused diagnostics until resumed`() {
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("erro")) }
        assertTrue(settings.paused)
        assertEquals(MessagingSettings.FAILURE_PAUSE_DIAGNOSTIC, settings.lastDiagnostic)

        // Próxima mensagem durante a pausa não pode apagar a causa da pausa por 3 falhas.
        settings.diagnostic("Robô desligado; não respondeu (Cliente)")
        assertEquals(MessagingSettings.FAILURE_PAUSE_DIAGNOSTIC, settings.lastDiagnostic)

        settings.recordOperationalResult(SendResult.Unavailable("Sem ação de resposta"))
        assertEquals(MessagingSettings.FAILURE_PAUSE_DIAGNOSTIC, settings.lastDiagnostic)

        // Religar limpa a proteção e volta a permitir novos diagnósticos.
        settings.paused = false
        settings.diagnostic("Robô retomado.")
        assertEquals("Robô retomado.", settings.lastDiagnostic)

        // Pausar manualmente depois de religar não reativa a trava de pausa por falhas.
        settings.paused = true
        settings.diagnostic("Robô desligado; não respondeu (Outro)")
        assertEquals("Robô desligado; não respondeu (Outro)", settings.lastDiagnostic)
    }

    @Test fun `dismissed confirmation warning persists across later sent replies and clears only on acknowledge`() {
        val clock = 1_700_000_003_000L
        val settings = MessagingSettings(context, now = { clock }).apply {
            operationalEnabled = true
            paused = false
        }
        val warningJoao =
            "A resposta para João já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        val warningMaria =
            "A resposta para Maria já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."

        settings.recordDismissedConfirmationWarning(warningJoao, 1_700_000_001_000L)
        settings.diagnostic(warningJoao)
        assertEquals(listOf(DismissedConfirmationWarning(warningJoao, 1_700_000_001_000L)), settings.dismissedConfirmationWarnings)

        // Próximo Sent de outro cliente sobrescreve lastDiagnostic, mas o aviso persistente continua lá.
        settings.recordOperationalResult(SendResult.Sent)
        assertEquals("Resposta encaminhada à ação Android; entrega não confirmada.", settings.lastDiagnostic)
        assertEquals(listOf(DismissedConfirmationWarning(warningJoao, 1_700_000_001_000L)), settings.dismissedConfirmationWarnings)

        // Religar também não apaga o aviso pendente de conferência.
        settings.paused = true
        settings.paused = false
        assertEquals(1, settings.dismissedConfirmationWarnings.size)

        // Novo aviso é mantido em lista curta (mais recente primeiro), sem apagar o anterior.
        settings.recordDismissedConfirmationWarning(warningMaria, 1_700_000_002_000L)
        assertEquals(
            listOf(
                DismissedConfirmationWarning(warningMaria, 1_700_000_002_000L),
                DismissedConfirmationWarning(warningJoao, 1_700_000_001_000L),
            ),
            MessagingSettings(context, now = { clock }).dismissedConfirmationWarnings,
        )

        // Só some quando o barbeiro toca "Já conferi" (clearDismissedConfirmationWarnings).
        assertEquals(2, settings.clearDismissedConfirmationWarnings())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        assertEquals("Resposta encaminhada à ação Android; entrega não confirmada.", settings.lastDiagnostic)

        // Quando lastDiagnostic ainda era o próprio aviso dispensado, conferir limpa ambos.
        settings.recordDismissedConfirmationWarning(warningJoao, 1_700_000_003_000L)
        settings.diagnostic(warningJoao)
        assertEquals(1, settings.clearDismissedConfirmationWarnings())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        assertEquals("Nenhum evento", settings.lastDiagnostic)
        assertEquals(0L, settings.lastDiagnosticAt)
    }

    @Test fun `dismissed confirmation warnings are encrypted at rest with fresh IV and no plaintext PII`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val clock = 1_700_000_000_000L
        val settings = MessagingSettings(context, now = { clock })
        val warning = "A resposta para Cliente Secreto já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."

        settings.recordDismissedConfirmationWarning(warning, clock)
        val storedFirst = requireNotNull(prefs.getString("op_dismissed_confirmations", null))
        assertTrue("valor gravado deve estar cifrado", storedFirst.startsWith(MessagingSettings.DISMISSED_ENCRYPTED_PREFIX))
        assertFalse("nome do cliente não pode aparecer em texto claro", storedFirst.contains("Cliente Secreto"))
        assertEquals(
            listOf(DismissedConfirmationWarning(warning, clock)),
            MessagingSettings(context, now = { clock }).dismissedConfirmationWarnings,
        )

        // Nova gravação precisa gerar IV/cifra diferentes.
        settings.recordDismissedConfirmationWarning(warning, clock + 1_000L)
        val storedSecond = requireNotNull(prefs.getString("op_dismissed_confirmations", null))
        assertTrue(storedSecond.startsWith(MessagingSettings.DISMISSED_ENCRYPTED_PREFIX))
        assertNotEquals("cada gravação deve usar IV aleatório novo", storedFirst, storedSecond)
        assertFalse(storedSecond.contains("Cliente Secreto"))
        assertEquals(
            listOf(DismissedConfirmationWarning(warning, clock + 1_000L)),
            settings.dismissedConfirmationWarnings,
        )
    }

    @Test fun `legacy plaintext dismissed confirmation JSON migrates transparently and re-encrypts on next write`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val clock = 1_700_000_000_000L
        val legacyValid = "A resposta para Ana Clara já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        val legacyExpired = "A resposta para Carlos Antigo já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        val expiredAt = clock - MessagingSettings.DISMISSED_WARNING_TTL_MS - 1L
        val legacyJson = """[{"message":"$legacyValid","recordedAt":$clock},{"message":"$legacyExpired","recordedAt":$expiredAt}]"""
        assertTrue(prefs.edit().putString("op_dismissed_confirmations", legacyJson).commit())

        val settings = MessagingSettings(context, now = { clock })
        assertEquals(listOf(DismissedConfirmationWarning(legacyValid, clock)), settings.dismissedConfirmationWarnings)

        val warningNew = "A resposta para Beatriz já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        settings.recordDismissedConfirmationWarning(warningNew, clock + 500L)
        val migrated = requireNotNull(prefs.getString("op_dismissed_confirmations", null))
        assertTrue(migrated.startsWith(MessagingSettings.DISMISSED_ENCRYPTED_PREFIX))
        assertFalse(migrated.contains("Ana Clara"))
        assertFalse(migrated.contains("Beatriz"))
        assertFalse(migrated.contains("Carlos Antigo"))
        assertEquals(
            listOf(
                DismissedConfirmationWarning(warningNew, clock + 500L),
                DismissedConfirmationWarning(legacyValid, clock),
            ),
            settings.dismissedConfirmationWarnings,
        )
    }

    @Test fun `dismissed confirmation warnings enforce 7 day TTL using injected clock`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val base = 1_700_000_000_000L
        var clock = base
        val settings = MessagingSettings(context, now = { clock })
        val warning = "A resposta para Pedro já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."

        assertEquals(7L * 86_400_000L, MessagingSettings.DISMISSED_WARNING_TTL_MS)
        settings.recordDismissedConfirmationWarning(warning, base)

        // Exatamente 7 dias: ainda válido.
        clock = base + MessagingSettings.DISMISSED_WARNING_TTL_MS
        assertEquals(listOf(DismissedConfirmationWarning(warning, base)), settings.dismissedConfirmationWarnings)

        // Relógio recuando para antes de recordedAt: não descarta por engano.
        clock = base - 5_000L
        assertEquals(listOf(DismissedConfirmationWarning(warning, base)), settings.dismissedConfirmationWarnings)

        // 7 dias + 1 ms: expirado na leitura.
        clock = base + MessagingSettings.DISMISSED_WARNING_TTL_MS + 1L
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        assertTrue(prefs.contains("op_dismissed_confirmations"))

        // clearDismissedConfirmationWarnings remove a chave expirada e devolve 0.
        assertEquals(0, settings.clearDismissedConfirmationWarnings())
        assertFalse(prefs.contains("op_dismissed_confirmations"))

        // Entrada com recordedAt <= 0L também é tratada como expirada.
        assertTrue(
            prefs.edit()
                .putString("op_dismissed_confirmations", """[{"message":"$warning","recordedAt":0}]""")
                .commit(),
        )
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test fun `secretBox encryption failure refuses plaintext storage and logs without PII`() {
        ShadowLog.clear()
        try {
            val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
            val clock = 1_700_000_000_000L
            val failingBox = object : SecretBox {
                override fun encrypt(plaintext: String): String? = null
                override fun decrypt(ciphertext: String): String = throw IllegalStateException("indisponível")
            }
            val settings = MessagingSettings(context, now = { clock }, secretBox = failingBox)

            assertFalse(settings.recordUnsentConfirmationWarningIfNew("Cliente Sigiloso", listOf("reply:sec-1")))
            assertFalse(settings.recordDismissedConfirmationWarning("Cliente Sigiloso"))
            assertFalse(settings.recordDismissedConfirmationWarning("   "))
            assertFalse("não pode gravar texto claro quando a cifra falha", prefs.contains("op_dismissed_confirmations"))
            assertFalse("não pode marcar outboxId como avisado sem gravar o aviso", prefs.contains("op_warned_confirmation_outbox_ids"))
            assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
            assertEquals(
                "sem cifra a dona vê um aviso sem nome",
                listOf(unsentConfirmationWarningMessage(null)),
                settings.dismissedConfirmationWarnings.map { it.message },
            )
            assertTrue("nome do cliente não pode ir em texto claro", prefs.all.values.none { "$it".contains("Cliente Sigiloso") })

            val logs = ShadowLog.getLogsForTag("MessagingSettings")
            assertTrue("deve registrar Log.w na falha ao cifrar", logs.isNotEmpty())
            assertTrue(logs.none { it.msg.orEmpty().contains("Cliente Sigiloso") })
        } finally {
            ShadowLog.clear()
        }
    }

    @Test fun `corrupted ciphertext legacy JSON and warned outbox IDs log only simpleName without PII`() {
        ShadowLog.clear()
        try {
            val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
            val clock = 1_700_000_000_000L
            val settings = MessagingSettings(context, now = { clock })

            // 1) Cifra adulterada/truncada.
            assertTrue(prefs.edit().putString("op_dismissed_confirmations", "enc1:invalido").commit())
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

            // 2) JSON legado corrompido contendo suposto nome de cliente.
            assertTrue(prefs.edit().putString("op_dismissed_confirmations", "{quebrado-Maria-Silva").commit())
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

            // 3) Lista de outboxIds corrompida contendo dado sensível.
            assertTrue(prefs.edit().putString("op_warned_confirmation_outbox_ids", "{quebrado-outbox-segredo").commit())
            assertFalse(settings.isConfirmationWarningRecorded("reply:x"))

            val logs = ShadowLog.getLogsForTag("MessagingSettings")
            assertEquals("os 3 erros devem emitir Log.w", 3, logs.size)
            assertTrue(logs.any { it.msg.orEmpty().contains("IllegalArgumentException") })
            assertTrue(logs.count { it.msg.orEmpty().contains("JSONException") } == 2)
            assertTrue(logs.none { it.msg.orEmpty().contains("Maria") || it.msg.orEmpty().contains("segredo") || it.msg.orEmpty().contains("invalido") })
        } finally {
            ShadowLog.clear()
        }
    }

    @Test fun `recordUnsentConfirmationWarningIfNew records once per outbox id and never repeats already warned ids`() {
        var clock = 1_700_000_001_000L
        val settings = MessagingSettings(context, now = { clock }).apply {
            operationalEnabled = true
            paused = false
        }
        val expectedMateus =
            "A resposta para Mateus Silva já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."

        assertTrue(settings.recordUnsentConfirmationWarningIfNew("Mateus Silva", listOf("reply:c1")))
        assertTrue(settings.isConfirmationWarningRecorded("reply:c1"))
        assertEquals(listOf(DismissedConfirmationWarning(expectedMateus, 1_700_000_001_000L)), settings.dismissedConfirmationWarnings)
        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
        assertFalse(settings.lastDiagnostic.contains("Mateus"))
        assertEquals(1_700_000_001_000L, settings.lastDiagnosticAt)

        // Repetir o mesmo outboxId não atualiza o aviso nem sobrescreve o diagnóstico.
        clock = 1_700_000_002_000L
        settings.diagnostic("Outro evento")
        assertFalse(settings.recordUnsentConfirmationWarningIfNew("Mateus Silva", listOf("reply:c1")))
        assertEquals(listOf(DismissedConfirmationWarning(expectedMateus, 1_700_000_001_000L)), settings.dismissedConfirmationWarnings)
        assertEquals("Outro evento", settings.lastDiagnostic)

        // Mesmo depois de "Já conferi", o mesmo outboxId continua marcado e não gera aviso repetido; diagnóstico distinto fica.
        assertEquals(1, settings.clearDismissedConfirmationWarnings())
        assertFalse(settings.recordUnsentConfirmationWarningIfNew("Mateus Silva", listOf("reply:c1")))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        assertEquals("Outro evento", settings.lastDiagnostic)

        // Novo outboxId no mesmo cliente grava normalmente; cliente vazio usa "cliente".
        assertTrue(settings.recordUnsentConfirmationWarningIfNew("Mateus Silva", listOf("reply:c1", "reply:c2")))
        assertTrue(settings.isConfirmationWarningRecorded("reply:c2"))
        assertEquals(listOf(DismissedConfirmationWarning(expectedMateus, 1_700_000_002_000L)), settings.dismissedConfirmationWarnings)
        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
        assertFalse(settings.lastDiagnostic.contains("Mateus"))

        clock = 1_700_000_003_000L
        assertTrue(settings.recordUnsentConfirmationWarningIfNew(null, listOf("reply:c3")))
        val expectedGenerico =
            "A resposta para cliente já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(expectedGenerico, settings.dismissedConfirmationWarnings.first().message)
        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
        assertFalse(settings.lastDiagnostic.contains("cliente", ignoreCase = true))
        assertEquals(1_700_000_003_000L, settings.lastDiagnosticAt)

        // "Já conferi" limpa também o diagnóstico genérico.
        assertEquals(2, settings.clearDismissedConfirmationWarnings())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        assertEquals("Nenhum evento", settings.lastDiagnostic)
        assertEquals(0L, settings.lastDiagnosticAt)

        // Espaços ao redor no diagnóstico salvo não impedem a limpeza ao conferir.
        clock = 1_700_000_004_000L
        settings.recordDismissedConfirmationWarning(expectedGenerico, clock)
        settings.diagnostic("  ${MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC}  ")
        assertEquals(1, settings.clearDismissedConfirmationWarnings())
        assertEquals("Nenhum evento", settings.lastDiagnostic)
        assertEquals(0L, settings.lastDiagnosticAt)
    }
    @Test fun `operational repeated failures pause and successful send resets failures`() {
        val settings = enabled()
        repeat(2) { settings.recordOperationalResult(SendResult.Failed("internal detail")) }
        assertFalse(settings.paused)
        settings.recordOperationalResult(SendResult.Sent)
        repeat(2) { settings.recordOperationalResult(SendResult.Failed("internal detail")) }
        assertFalse(settings.paused)
        settings.recordOperationalResult(SendResult.Failed("internal detail"))
        assertTrue(settings.paused)
        assertFalse(settings.lastDiagnostic.contains("internal detail"))
    }

    @Test fun `single unavailable message exhausting all retries counts only one operational failure and does not pause robot`() = runTest {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        val chat = "wa:" + "a".repeat(64)
        val batch = OperationalBatch(
            identityHash = chat,
            identitySource = OperationalIdentitySource.SHORTCUT,
            displayLabel = "Cliente",
            events = listOf(OperationalEvent("m1", "oi", 1_000L, own = false)),
        )
        val unavailable = SendResult.Unavailable("Sem ação de resposta")

        // Tentativa 0: retry agendado -> não contabiliza falha.
        val retry0 = finalizeOperationalAttempt(
            result = unavailable,
            work = QueuedOperationalWork(batch, "key-1", attempt = 0),
            settings = settings,
            canRetry = { true },
            findPendingRetryAt = { 2_000L },
        )
        assertEquals(RetryDirective(2_000L), retry0)
        assertEquals(0, prefs.getInt("op_failures", 0))
        assertFalse(settings.paused)

        // Tentativa 1: retry agendado -> ainda não contabiliza falha.
        val retry1 = finalizeOperationalAttempt(
            result = unavailable,
            work = QueuedOperationalWork(batch, "key-1", attempt = 1),
            settings = settings,
            canRetry = { true },
            findPendingRetryAt = { 7_000L },
        )
        assertEquals(RetryDirective(7_000L), retry1)
        assertEquals(0, prefs.getInt("op_failures", 0))
        assertFalse(settings.paused)

        // Tentativa 2 (MAX_RETRIES): resultado terminal -> contabiliza exatamente 1 falha e mantém robô ativo.
        val retry2 = finalizeOperationalAttempt(
            result = unavailable,
            work = QueuedOperationalWork(batch, "key-1", attempt = OperationalEventDispatcher.MAX_RETRIES),
            settings = settings,
            canRetry = { true },
            findPendingRetryAt = { 12_000L },
        )
        assertNull(retry2)
        assertEquals(1, prefs.getInt("op_failures", 0))
        assertFalse("Uma única mensagem falhando todas as tentativas não pode pausar o robô", settings.paused)
    }

    @Test fun `terminal results count at most one failure per message reset on sent and pause only after three terminal failures`() = runTest {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        val chat = "wa:" + "b".repeat(64)
        fun work(eventId: String, attempt: Int) = QueuedOperationalWork(
            batch = OperationalBatch(
                identityHash = chat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Cliente",
                events = listOf(OperationalEvent(eventId, "oi", 1_000L, own = false)),
            ),
            notificationKey = "key-$eventId",
            attempt = attempt,
        )

        // Mensagem 1: Failed é terminal imediatamente -> 1 falha.
        assertNull(
            finalizeOperationalAttempt(
                result = SendResult.Failed("erro"),
                work = work("f1", attempt = 0),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { 2_000L },
            ),
        )
        assertEquals(1, prefs.getInt("op_failures", 0))
        assertFalse(settings.paused)

        // Mensagem 2: Unavailable sem nova tentativa pendente é terminal -> 2 falhas.
        assertNull(
            finalizeOperationalAttempt(
                result = SendResult.Unavailable("Sem ação"),
                work = work("f2", attempt = 0),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { null },
            ),
        )
        assertEquals(2, prefs.getInt("op_failures", 0))
        assertFalse(settings.paused)

        // Mensagem 3: Unavailable na tentativa 0 com retry agendado não soma a 3ª falha nem pausa.
        assertEquals(
            RetryDirective(2_000L),
            finalizeOperationalAttempt(
                result = SendResult.Unavailable("Temporário"),
                work = work("ok3", attempt = 0),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { 2_000L },
            ),
        )
        assertEquals(2, prefs.getInt("op_failures", 0))
        assertFalse(settings.paused)

        // Mensagem 3 envia na tentativa 1 -> zera falhas.
        assertNull(
            finalizeOperationalAttempt(
                result = SendResult.Sent,
                work = work("ok3", attempt = 1),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { null },
            ),
        )
        assertEquals(0, prefs.getInt("op_failures", 0))
        assertFalse(settings.paused)

        // Resultado null e Unavailable de cota nunca contam falha.
        assertNull(
            finalizeOperationalAttempt(
                result = null,
                work = work("n1", attempt = 0),
                settings = settings,
                canRetry = { false },
                findPendingRetryAt = { null },
            ),
        )
        assertNull(
            finalizeOperationalAttempt(
                result = SendResult.Unavailable(MessagingSettings.RATE_LIMIT_UNAVAILABLE_REASON),
                work = work("q1", attempt = 0),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { 2_000L },
            ),
        )
        assertEquals(0, prefs.getInt("op_failures", 0))

        // Três mensagens distintas com falha terminal pausam o robô apenas na 3ª.
        assertNull(
            finalizeOperationalAttempt(
                result = SendResult.Unavailable("Sem ação de resposta"),
                work = work("t1", attempt = 0),
                settings = settings,
                canRetry = { false },
                findPendingRetryAt = { 2_000L },
            ),
        )
        assertEquals(1, prefs.getInt("op_failures", 0))
        assertFalse(settings.paused)

        assertNull(
            finalizeOperationalAttempt(
                result = SendResult.Failed("erro"),
                work = work("t2", attempt = 0),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { 2_000L },
            ),
        )
        assertEquals(2, prefs.getInt("op_failures", 0))
        assertFalse(settings.paused)

        assertNull(
            finalizeOperationalAttempt(
                result = SendResult.Unavailable("Sem ação de resposta"),
                work = work("t3", attempt = OperationalEventDispatcher.MAX_RETRIES),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { 2_000L },
            ),
        )
        assertEquals(3, prefs.getInt("op_failures", 0))
        assertTrue(settings.paused)
    }

    @Test fun `pause and consent each block replies`() = runTest {
        val settings = MessagingSettings(context)
        val adapter = FakeMessagingAdapter()
        val processor = TestReplyProcessor(settings, adapter) { 2000L }
        processor.process(event())
        settings.paused = false
        processor.process(event("second"))
        assertTrue(adapter.sent.isEmpty())
    }

    @Test fun `dedup survives processor and settings recreation`() = runTest {
        val settings = enabled()
        val adapter = FakeMessagingAdapter()
        TestReplyProcessor(settings, adapter) { 2000L }.process(event())
        TestReplyProcessor(MessagingSettings(context), adapter) { 100000L }.process(event())
        assertEquals(1, adapter.sent.size)
        assertFalse(settings.lastDiagnostic.contains("Cliente"))
        assertFalse(settings.lastDiagnostic.contains("teste salão em dia"))
    }

    @Test fun `only explicit test command replies and replies cannot cascade`() = runTest {
        val settings = enabled()
        val adapter = FakeMessagingAdapter()
        val processor = TestReplyProcessor(settings, adapter) { 2000L }
        processor.process(event().copy(body = "Olá"))
        processor.process(event("old-cmd").copy(body = "teste barber flow"))
        processor.process(event("echo").copy(body = TestReplyProcessor.REPLY))
        assertTrue(adapter.sent.isEmpty())

        processor.process(event("with-accent", "chat-a", "teste salão em dia"))
        processor.process(event("no-accent", "chat-b", "teste salao em dia"))
        assertEquals(
            listOf(
                "chat-a" to "Salão em Dia: resposta de teste recebida. Nenhum agendamento foi criado.",
                "chat-b" to "Salão em Dia: resposta de teste recebida. Nenhum agendamento foi criado.",
            ),
            adapter.sent,
        )
    }

    @Test fun `per conversation cooldown preserves independent chats`() = runTest {
        val adapter = FakeMessagingAdapter()
        val processor = TestReplyProcessor(enabled(), adapter) { 2000L }
        processor.process(event())
        processor.process(event("second"))
        processor.process(event("third", "other"))
        assertEquals(2, adapter.sent.size)
    }

    @Test fun `three failures pause automatically and are not retried`() = runTest {
        val settings = enabled()
        val processor = TestReplyProcessor(settings, FakeMessagingAdapter(fail = true)) { 2000L }
        repeat(3) { processor.process(event("e$it", "c$it")) }
        assertTrue(settings.paused)
    }

    @Test fun `stale notification does not trigger delayed reply`() = runTest {
        val adapter = FakeMessagingAdapter()
        TestReplyProcessor(enabled(), adapter) { 600001L }.process(event())
        assertTrue(adapter.sent.isEmpty())
    }

    @Test fun `clearing local data disables sending and removes consent`() = runTest {
        val settings = enabled()
        val adapter = FakeMessagingAdapter()
        TestReplyProcessor(settings, adapter) { 2000L }.process(event())
        settings.clearLocalData()
        val reopened = MessagingSettings(context)
        TestReplyProcessor(reopened, adapter) { 3000L }.process(event())
        assertTrue(reopened.paused)
        assertFalse(reopened.testRepliesEnabled)
        assertEquals(1, adapter.sent.size)
    }

    @Test fun `concurrent consumers cannot send the same event twice`() = runTest {
        val settings = enabled()
        val adapter = FakeMessagingAdapter()
        repeat(10) {
            launch { TestReplyProcessor(settings, adapter) { 2000L }.process(event()) }
        }
        testScheduler.advanceUntilIdle()
        assertEquals(1, adapter.sent.size)
    }

    private fun enabled() = MessagingSettings(context).apply { paused = false; testRepliesEnabled = true }
}
