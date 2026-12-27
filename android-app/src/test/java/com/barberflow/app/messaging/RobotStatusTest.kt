package com.barberflow.app.messaging

import com.barberflow.app.conversationDisplayName
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.activation.TRIAL_EXPIRED_MESSAGE
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.conversas.robotHeaderStatus
import com.barberflow.app.instalacao.ALERTS_OFF_TEXT
import com.barberflow.app.instalacao.blockedAlertsText
import com.barberflow.app.screens.CONVERSATIONS_UNCHECKED_TEXT
import com.barberflow.app.screens.ConversationsAttentionModel
import com.barberflow.app.screens.RobotBannerKind
import com.barberflow.app.screens.TrialBannerModel
import com.barberflow.app.screens.buildConversationsAttention
import com.barberflow.app.screens.buildTrialBanner
import com.barberflow.app.screens.buildRobotBannerModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** O robô só aparece "ligado" quando todo sinal está a favor (Foco 2 da revisão). */
class RobotStatusTest {
    private val ok = RobotStatus(licensed = true, notificationPermission = true, listenerConnected = true, operationalConsent = true, paused = false)

    @Test fun `active only when every signal agrees`() {
        assertTrue(ok.isActive)
    }

    @Test fun `any single signal against it makes the robot inactive`() {
        assertFalse(ok.copy(licensed = false).isActive)
        assertFalse(ok.copy(notificationPermission = false).isActive)
        assertFalse(ok.copy(listenerConnected = false).isActive)
        assertFalse(ok.copy(operationalConsent = false).isActive)
        assertFalse(ok.copy(paused = true).isActive)
        assertFalse(ok.copy(whatsappBusinessInstalled = false).isActive)
    }

    @Test fun `robot is inactive without WhatsApp Business across all 64 signal combinations`() {
        var active = 0
        for (mask in 0 until 64) {
            val status = RobotStatus(
                licensed = mask and 1 != 0,
                notificationPermission = mask and 2 != 0,
                listenerConnected = mask and 4 != 0,
                operationalConsent = mask and 8 != 0,
                paused = mask and 16 != 0,
                whatsappBusinessInstalled = mask and 32 != 0,
            )
            if (status.isActive) active++
        }
        assertEquals("só licença+permissão+serviço+consentimento+WhatsApp Business sem pausa liga", 1, active)
    }

    @Test fun `every combination other than all-good is inactive`() {
        var active = 0
        for (mask in 0 until 32) {
            val status = RobotStatus(mask and 1 != 0, mask and 2 != 0, mask and 4 != 0, mask and 8 != 0, mask and 16 != 0)
            if (status.isActive) active++
        }
        assertEquals("só licença+permissão+serviço+consentimento sem pausa liga", 1, active)
    }

    @Test fun `status counts separate needs-you from blocked and never alert on unlinked or blocked`() {
        fun binding(id: String, client: String?, paused: Boolean, blocked: Boolean = false, streak: Int = 0) =
            MessagingBindingEntity(id, "x", client, paused, 0, blocked = blocked, invalidStreak = streak)
        fun session(id: String, step: String) = ConversationSessionEntity(id, "c", step, null, null, null, null, false, 0, "k")
        val bindings = listOf(
            binding("a", null, paused = false),                      // livre (sem alerta)
            binding("b", "c1", paused = true),                       // você assumiu -> needsYou
            binding("c", "c2", paused = false),                      // HUMAN -> needsYou
            binding("d", "c3", paused = true, streak = 3),           // corta-loop -> needsYou
            binding("e", "c4", paused = false),                      // robô atendendo
            binding("f", "c5", paused = true, blocked = true),       // bloqueado (não conta em needsYou)
            binding("g", null, paused = true, blocked = true),       // bloqueado sem cliente
        )
        val sessions = listOf(session("c", "HUMAN"), session("e", "SERVICE"))
        assertEquals(ConversationStatusCounts(needsYou = 3, blocked = 2), conversationStatusCounts(bindings, sessions))
        // Compatibilidade com InstalacaoLogic: bloqueados não entram como sem vínculo nem pausados.
        assertEquals(1 to 3, conversationAttention(bindings, sessions))
    }

    @Test fun `display state and display name reflect user-facing labels without internal codes`() {
        val active = MessagingBindingEntity("wa:" + "a".repeat(64), "João do Zap", "c1", paused = false, lastSeenAt = 1)
        val tookOver = active.copy(paused = true)
        val loopPaused = active.copy(paused = true, invalidStreak = 3)
        val blocked = active.copy(blocked = true, paused = true)
        val humanSession = ConversationSessionEntity(active.conversationId, "c1", "HUMAN", null, null, null, null, false, 1, "k")

        assertEquals(ConversationDisplayState.ROBOT_ACTIVE, conversationDisplayState(active, null))
        assertEquals(ConversationDisplayState.OWNER_TOOK_OVER, conversationDisplayState(tookOver, null))
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(loopPaused, null))
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(active, humanSession))
        assertEquals(ConversationDisplayState.BLOCKED, conversationDisplayState(blocked, humanSession))

        val provisional = ClientEntity("c1", "João do Zap", "", source = "whatsapp", nameConfirmed = false)
        val confirmed = ClientEntity("c1", "João Silva", "", source = "whatsapp", nameConfirmed = true)
        assertEquals("João do Zap", conversationDisplayName(active, provisional))
        assertEquals("João Silva", conversationDisplayName(active, confirmed))
        assertFalse(conversationDisplayName(active, confirmed).contains("aaaaaaaa"))
    }

    @Test fun `no conversations means nothing needs attention and unlinked or blocked do not trigger alert`() {
        assertEquals(ConversationStatusCounts(0, 0), conversationStatusCounts(emptyList(), emptyList()))
        assertFalse(ok.needsAttention)
        assertFalse(ok.copy(awaitingLink = 3).needsAttention)
        assertFalse(ok.copy(blockedConversations = 5).needsAttention)
        assertTrue(ok.copy(pausedConversations = 1).needsAttention)
    }

    @Test fun `shared client puts both non-blocked conversations in needs-you while a blocked duplicate does not`() {
        val first = MessagingBindingEntity("wa:" + "1".repeat(64), "Carlos", "c1", paused = false, lastSeenAt = 200)
        val second = MessagingBindingEntity("wa:" + "2".repeat(64), "João", "c1", paused = true, lastSeenAt = 100)
        val bothNonBlocked = listOf(first, second)
        val shared = sharedClientIds(bothNonBlocked)

        assertEquals(setOf("c1"), shared)
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(first, null, shared))
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(second, null, shared))
        assertEquals(ConversationStatusCounts(needsYou = 2, blocked = 0), conversationStatusCounts(bothNonBlocked, emptyList()))
        assertEquals(0 to 2, conversationAttention(bothNonBlocked, emptyList()))

        val blockedDuplicate = second.copy(blocked = true, paused = true)
        val oneBlockedOneActive = listOf(first, blockedDuplicate)
        val sharedWithBlocked = sharedClientIds(oneBlockedOneActive)

        assertTrue(sharedWithBlocked.isEmpty())
        assertEquals(ConversationDisplayState.ROBOT_ACTIVE, conversationDisplayState(first, null, sharedWithBlocked))
        assertEquals(ConversationDisplayState.BLOCKED, conversationDisplayState(blockedDuplicate, null, sharedWithBlocked))
        assertEquals(ConversationStatusCounts(needsYou = 0, blocked = 1), conversationStatusCounts(oneBlockedOneActive, emptyList()))
        assertEquals(0 to 0, conversationAttention(oneBlockedOneActive, emptyList()))

        val unlinkedA = first.copy(clientId = null)
        val unlinkedB = second.copy(clientId = null, paused = false)
        assertTrue(sharedClientIds(listOf(unlinkedA, unlinkedB)).isEmpty())
        assertEquals(ConversationDisplayState.ROBOT_ACTIVE, conversationDisplayState(unlinkedA, null, sharedClientIds(listOf(unlinkedA, unlinkedB))))
    }

    @Test fun `android below 9 makes robot inactive and exposes unsupported android message`() {
        val unsupported = ok.copy(androidSupported = false)
        assertFalse(unsupported.isActive)
        assertEquals(
            "O robô precisa do Android 9 ou mais novo para responder. A agenda funciona normalmente.",
            unsupported.unsupportedAndroidMessage,
        )
        assertNull(ok.unsupportedAndroidMessage)
        assertFalse(isAndroidSupportedForRobot(26))
        assertFalse(isAndroidSupportedForRobot(27))
        assertTrue(isAndroidSupportedForRobot(28))
    }

    @Test fun `Hoje robot banner shows unsupported android message without active state or Ligar action below api 28`() {
        for (sdk in listOf(26, 27)) {
            val supported = isAndroidSupportedForRobot(sdk)
            for (candidate in listOf(
                ok.copy(androidSupported = supported),
                ok.copy(androidSupported = supported, paused = true),
                ok.copy(androidSupported = supported, whatsappBusinessInstalled = false),
            )) {
                val banner = buildRobotBannerModel(candidate)
                assertEquals(RobotBannerKind.UNSUPPORTED_ANDROID, banner.kind)
                assertEquals(UNSUPPORTED_ANDROID_ROBOT_MESSAGE, banner.text)
                assertNull(banner.actionLabel)
            }
        }

        val activeBanner = buildRobotBannerModel(ok.copy(androidSupported = isAndroidSupportedForRobot(28)))
        assertEquals(RobotBannerKind.ACTIVE, activeBanner.kind)
        assertEquals("Robô respondendo no WhatsApp", activeBanner.text)
        assertNull(activeBanner.actionLabel)

        val offBanner = buildRobotBannerModel(ok.copy(paused = true))
        assertEquals(RobotBannerKind.OFF, offBanner.kind)
        assertEquals("Robô desligado no WhatsApp", offBanner.text)
        assertEquals("Ligar", offBanner.actionLabel)

        val missingBusinessBanner = buildRobotBannerModel(ok.copy(whatsappBusinessInstalled = false))
        assertEquals(RobotBannerKind.MISSING_WHATSAPP_BUSINESS, missingBusinessBanner.kind)
        assertEquals("Instalar", missingBusinessBanner.actionLabel)

        val checkingBanner = buildRobotBannerModel(null)
        assertEquals(RobotBannerKind.CHECKING, checkingBanner.kind)
        assertNull(checkingBanner.actionLabel)
    }

    @Test fun `Hoje robot banner points to Activation when unlicensed`() {
        for (candidate in listOf(
            ok.copy(licensed = false),
            ok.copy(licensed = false, paused = true, whatsappBusinessInstalled = false, alertsEnabled = false),
        )) {
            val banner = buildRobotBannerModel(candidate)
            assertEquals(RobotBannerKind.MISSING_ACTIVATION, banner.kind)
            assertEquals("Ative o aparelho para o robô responder", banner.text)
            assertEquals("Ativar", banner.actionLabel)
            assertNull(banner.alertsOffText)
            assertNull(banner.alertsActionLabel)
        }
    }

    // ---- teste grátis na tela Hoje (desenho 19/12/2026, emendas 1 e 10) ----

    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    private val trialEnd = Instant.parse("2026-12-27T02:59:59Z") // sábado, 26/12, 23:59:59 em São Paulo

    @Test fun `trial banner shows the end day in the business zone, highlighted only with two days or less`() {
        assertEquals(
            TrialBannerModel("Teste grátis: termina sábado, 26/12", "Ver", highlighted = false),
            buildTrialBanner(ok.copy(trialEndsAt = trialEnd), saoPaulo),
        )
        assertEquals(
            TrialBannerModel("Teste grátis: termina sábado, 26/12", "Ver", highlighted = true),
            buildTrialBanner(ok.copy(trialEndsAt = trialEnd, trialEndingSoon = true), saoPaulo),
        )
        // Controle: o dia depende do fuso do negócio, não do UTC.
        assertEquals(
            "Teste grátis: termina domingo, 27/12",
            buildTrialBanner(ok.copy(trialEndsAt = trialEnd), ZoneOffset.UTC)?.text,
        )
    }

    @Test fun `no trial banner outside an active trial`() {
        assertNull(buildTrialBanner(null, saoPaulo))
        assertNull(buildTrialBanner(ok, saoPaulo))
        assertNull(buildTrialBanner(ok.copy(licensed = false, trialExpired = true), saoPaulo))
    }

    @Test fun `Hoje expired trial shows the design sentence and offers to send the device code`() {
        val expired = ok.copy(licensed = false, trialExpired = true, deviceCode = "ABCD-EFGH")
        assertEquals(
            "Seu teste acabou. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente.",
            TRIAL_EXPIRED_MESSAGE,
        )
        val banner = buildRobotBannerModel(expired)
        assertEquals(RobotBannerKind.MISSING_ACTIVATION, banner.kind)
        assertEquals(TRIAL_EXPIRED_MESSAGE, banner.text)
        assertEquals("Enviar meu código", banner.actionLabel)
        assertTrue(banner.sharesDeviceCode)
        // Sem o código do aparelho não há o que enviar: o toque leva à Ativação.
        val noCode = buildRobotBannerModel(expired.copy(deviceCode = null))
        assertEquals(TRIAL_EXPIRED_MESSAGE, noCode.text)
        assertEquals("Ativar", noCode.actionLabel)
        assertFalse(noCode.sharesDeviceCode)
        // Controle: sem teste vencido continua o texto de sempre, sem compartilhar.
        val plain = buildRobotBannerModel(ok.copy(licensed = false))
        assertEquals("Ative o aparelho para o robô responder", plain.text)
        assertFalse(plain.sharesDeviceCode)
        assertEquals(RobotBannerKind.UNSUPPORTED_ANDROID, buildRobotBannerModel(expired.copy(androidSupported = false)).kind)
    }

    // ---- plano pago com prazo na tela inicial ----

    private val paidEnd = Instant.parse("2026-04-19T02:59:59Z") // sábado, 18/04, 23:59:59 em São Paulo

    @Test fun `paid banner shows only in the last five days, always highlighted, in the business zone`() {
        // Com mais de 5 dias (paidEndingSoon = false): nenhuma faixa no painel.
        assertNull(buildTrialBanner(ok.copy(paidEndsAt = paidEnd, paidEndingSoon = false), saoPaulo))
        // Nos últimos 5 dias (paidEndingSoon = true): faixa em destaque com a frase exata.
        assertEquals(
            TrialBannerModel("Seu plano termina sábado, 18/04. Fale com a gente para renovar.", "Ver", highlighted = true),
            buildTrialBanner(ok.copy(paidEndsAt = paidEnd, paidEndingSoon = true), saoPaulo),
        )
        // Controle negativo: o fuso do negócio manda, não o UTC.
        assertEquals(
            "Seu plano termina domingo, 19/04. Fale com a gente para renovar.",
            buildTrialBanner(ok.copy(paidEndsAt = paidEnd, paidEndingSoon = true), ZoneOffset.UTC)?.text,
        )
        // Vencido: não aparece como faixa de plano ativo.
        assertNull(buildTrialBanner(ok.copy(licensed = false, paidEndsAt = paidEnd, paidEndingSoon = true, paidExpired = true), saoPaulo))
    }

    @Test fun `Hoje expired paid plan shows the ended sentence with business-zone date and the same share button`() {
        val expired = ok.copy(licensed = false, paidEndsAt = paidEnd, paidExpired = true, deviceCode = "ABCD-EFGH")
        val expectedSp =
            "Seu plano terminou em 18/04. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente."
        val banner = buildRobotBannerModel(expired, saoPaulo)
        assertEquals(RobotBannerKind.MISSING_ACTIVATION, banner.kind)
        assertEquals(expectedSp, banner.text)
        assertEquals("Enviar meu código", banner.actionLabel)
        assertTrue(banner.sharesDeviceCode)
        // Controle negativo: fuso UTC mudaria o dia para 19/04.
        assertEquals(
            "Seu plano terminou em 19/04. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente.",
            buildRobotBannerModel(expired, ZoneOffset.UTC).text,
        )
        // Sem deviceCode: botão cai para "Ativar" (mesma estrutura do fim do teste).
        val noCode = buildRobotBannerModel(expired.copy(deviceCode = null), saoPaulo)
        assertEquals(expectedSp, noCode.text)
        assertEquals("Ativar", noCode.actionLabel)
        assertFalse(noCode.sharesDeviceCode)
        assertEquals(RobotBannerKind.UNSUPPORTED_ANDROID, buildRobotBannerModel(expired.copy(androidSupported = false), saoPaulo).kind)
    }

    @Test fun `expired pause shows as active and is excluded from paused and attention counts while exceptions stay paused`() {
        val t0 = 1_700_000_000_000L
        val beforeExpiry = t0 + PAUSE_AUTO_RESUME_MS - 1L
        val atExpiry = t0 + PAUSE_AUTO_RESUME_MS

        val ownerPaused = MessagingBindingEntity("wa:1", "João", "c1", paused = true, lastSeenAt = t0, pausedAt = t0)
        val rateLimited = MessagingBindingEntity("wa:2", "Maria", "c2", paused = true, lastSeenAt = t0, invalidStreak = 3, pausedAt = t0)
        val humanAnswered = MessagingBindingEntity("wa:3", "Pedro", "c3", paused = true, lastSeenAt = t0, pausedAt = t0)
        val humanUnanswered = MessagingBindingEntity("wa:4", "Ana", "c4", paused = false, lastSeenAt = t0, pausedAt = 0L)
        val permanentPaused = MessagingBindingEntity("wa:5", "Lucas", "c5", paused = true, lastSeenAt = t0, pausedAt = 0L)
        val blocked = MessagingBindingEntity("wa:6", "Spam", "c6", paused = true, lastSeenAt = t0, blocked = true, pausedAt = 0L)
        val sharedA = MessagingBindingEntity("wa:7", "Dup A", "c-dup", paused = true, lastSeenAt = t0, pausedAt = t0)
        val sharedB = MessagingBindingEntity("wa:8", "Dup B", "c-dup", paused = false, lastSeenAt = t0, pausedAt = 0L)

        val sessions = listOf(
            ConversationSessionEntity("wa:3", "c3", "HUMAN", null, null, null, null, false, t0, "k3"),
            ConversationSessionEntity("wa:4", "c4", "HUMAN", null, null, null, null, false, t0, "k4"),
        )
        val all = listOf(ownerPaused, rateLimited, humanAnswered, humanUnanswered, permanentPaused, blocked, sharedA, sharedB)
        val shared = sharedClientIds(all)

        // 1 ms antes de completar 1 hora: ownerPaused, rateLimited e humanAnswered continuam pausados / precisando do dono.
        assertEquals(ConversationDisplayState.OWNER_TOOK_OVER, conversationDisplayState(ownerPaused, null, shared, beforeExpiry))
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(rateLimited, null, shared, beforeExpiry))
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(humanAnswered, sessions[0], shared, beforeExpiry))
        assertEquals(ConversationStatusCounts(needsYou = 7, blocked = 1), conversationStatusCounts(all, sessions, beforeExpiry))
        assertEquals(0 to 7, conversationAttention(all, sessions, beforeExpiry))

        // Em 60 min exatos: ownerPaused, rateLimited e humanAnswered aparecem como ativos; exceções continuam fora da regra.
        assertEquals(ConversationDisplayState.ROBOT_ACTIVE, conversationDisplayState(ownerPaused, null, shared, atExpiry))
        assertEquals(ConversationDisplayState.ROBOT_ACTIVE, conversationDisplayState(rateLimited, null, shared, atExpiry))
        assertEquals(ConversationDisplayState.ROBOT_ACTIVE, conversationDisplayState(humanAnswered, sessions[0], shared, atExpiry))
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(humanUnanswered, sessions[1], shared, atExpiry))
        assertEquals(ConversationDisplayState.OWNER_TOOK_OVER, conversationDisplayState(permanentPaused, null, shared, atExpiry))
        assertEquals(ConversationDisplayState.BLOCKED, conversationDisplayState(blocked, null, shared, atExpiry))
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(sharedA, null, shared, atExpiry))
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(sharedB, null, shared, atExpiry))
        assertEquals(ConversationStatusCounts(needsYou = 4, blocked = 1), conversationStatusCounts(all, sessions, atExpiry))
        assertEquals(0 to 4, conversationAttention(all, sessions, atExpiry))
    }

    @Test fun `unanswered HUMAN limit pause with non-zero pausedAt stays NEEDS_YOU after 1 hour until owner resets streak`() {
        val t0 = 1_700_000_000_000L
        val atExpiry = t0 + PAUSE_AUTO_RESUME_MS
        val muchLater = t0 + PAUSE_AUTO_RESUME_MS * 5

        val humanLimitLegacy = MessagingBindingEntity(
            conversationId = "wa:human-limit",
            displayLabel = "Maria",
            clientId = "c1",
            paused = true,
            lastSeenAt = t0,
            invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
            pausedAt = t0,
        )
        val humanSession = ConversationSessionEntity(
            conversationId = "wa:human-limit",
            clientId = "c1",
            step = "HUMAN",
            service = null,
            professional = null,
            date = null,
            time = null,
            paused = false,
            updatedAt = t0,
            bookingKey = "k-hl",
        )

        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(humanLimitLegacy, humanSession, now = atExpiry))
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(humanLimitLegacy, humanSession, now = muchLater))
        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            conversationStatusCounts(listOf(humanLimitLegacy), listOf(humanSession), now = muchLater),
        )
        assertEquals(0 to 1, conversationAttention(listOf(humanLimitLegacy), listOf(humanSession), now = muchLater))

        // Controle: depois que o dono responde (streak zerado), a mesma pausa volta a ser ativa ao completar 1 h.
        val answeredByOwner = humanLimitLegacy.copy(invalidStreak = 0)
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(answeredByOwner, humanSession, now = atExpiry - 1L))
        assertEquals(ConversationDisplayState.ROBOT_ACTIVE, conversationDisplayState(answeredByOwner, humanSession, now = atExpiry))
        assertEquals(
            ConversationStatusCounts(needsYou = 0, blocked = 0),
            conversationStatusCounts(listOf(answeredByOwner), listOf(humanSession), now = atExpiry),
        )
        assertEquals(0 to 0, conversationAttention(listOf(answeredByOwner), listOf(humanSession), now = atExpiry))
    }

    @Test fun `Hoje conversations attention distinguishes unchecked failure from real zero`() {
        assertTrue("padrão preserva quem já constrói RobotStatus", ok.contagemConferida)
        assertNull(buildConversationsAttention(null))
        assertNull("zero de verdade não mostra cartão", buildConversationsAttention(ok.copy(pausedConversations = 0, contagemConferida = true)))
        assertEquals(
            ConversationsAttentionModel.Pending(count = 2, summary = "2 conversas precisam de você"),
            buildConversationsAttention(ok.copy(pausedConversations = 2, contagemConferida = true)),
        )
        assertEquals(
            ConversationsAttentionModel.Unchecked,
            buildConversationsAttention(ok.copy(pausedConversations = 0, contagemConferida = false)),
        )
        assertEquals("Não deu para conferir as conversas agora", CONVERSATIONS_UNCHECKED_TEXT)
    }

    @Test fun `Hoje banner switches to attention when robot is active with a booking gap, keeps alerts notice, and leaves other states unchanged`() {
        val gap = "Sem nenhum serviço ativo, o robô não consegue marcar horário."
        val withGap = buildRobotBannerModel(ok.copy(alertsState = RobotAlertsState.StopAlertsOff), bookingGapMessage = gap)
        assertTrue("falta de cadastro não altera RobotStatus.isActive", ok.isActive)
        assertEquals(RobotBannerKind.MISSING_BOOKING_SETUP, withGap.kind)
        assertEquals(gap, withGap.text)
        assertEquals("Arrumar", withGap.actionLabel)
        assertEquals(ALERTS_OFF_TEXT, withGap.alertsOffText)
        assertEquals("Ligar avisos", withGap.alertsActionLabel)

        val withGapAndBarberRequestOff = buildRobotBannerModel(
            ok.copy(
                alertsState = RobotAlertsState.ChannelsOff(
                    channelNames = listOf(BarberRequestAlerts.CHANNEL_NAME),
                    includesBarberRequest = true,
                ),
            ),
            bookingGapMessage = gap,
        )
        assertEquals(RobotBannerKind.MISSING_BOOKING_SETUP, withGapAndBarberRequestOff.kind)
        assertEquals(blockedAlertsText(listOf(BarberRequestAlerts.CHANNEL_NAME)), withGapAndBarberRequestOff.alertsOffText)
        assertEquals("Ligar avisos", withGapAndBarberRequestOff.alertsActionLabel)

        val withGapAndAlertsOn = buildRobotBannerModel(ok, bookingGapMessage = gap)
        assertEquals(RobotBannerKind.MISSING_BOOKING_SETUP, withGapAndAlertsOn.kind)
        assertNull(withGapAndAlertsOn.alertsOffText)
        assertNull(withGapAndAlertsOn.alertsActionLabel)

        val withGapAndOtherChannelOff = buildRobotBannerModel(
            ok.copy(
                alertsState = RobotAlertsState.ChannelsOff(
                    channelNames = listOf(BookingAlerts.CHANNEL_NAME),
                    includesBarberRequest = false,
                ),
            ),
            bookingGapMessage = gap,
        )
        assertNull(withGapAndOtherChannelOff.alertsOffText)
        assertNull(withGapAndOtherChannelOff.alertsActionLabel)

        val ready = buildRobotBannerModel(ok, bookingGapMessage = null)
        assertEquals(RobotBannerKind.ACTIVE, ready.kind)
        assertEquals("Robô respondendo no WhatsApp", ready.text)

        assertEquals(RobotBannerKind.CHECKING, buildRobotBannerModel(null, bookingGapMessage = gap).kind)
        assertEquals(RobotBannerKind.OFF, buildRobotBannerModel(ok.copy(paused = true), bookingGapMessage = gap).kind)
        assertEquals(RobotBannerKind.MISSING_ACTIVATION, buildRobotBannerModel(ok.copy(licensed = false), bookingGapMessage = gap).kind)
        assertEquals(
            RobotBannerKind.MISSING_WHATSAPP_BUSINESS,
            buildRobotBannerModel(ok.copy(whatsappBusinessInstalled = false), bookingGapMessage = gap).kind,
        )
        assertEquals(
            RobotBannerKind.UNSUPPORTED_ANDROID,
            buildRobotBannerModel(ok.copy(androidSupported = false), bookingGapMessage = gap).kind,
        )
    }

    @Test fun `Hoje robot banner points to robot setup guide using robotHeaderStatus text when licensed setup is incomplete`() {
        val gap = "Sem nenhum serviço ativo, o robô não consegue marcar horário."
        val cases = listOf(
            ok.copy(operationalConsent = false, notificationPermission = false, paused = true, listenerConnected = false, whatsappBusinessInstalled = false),
            ok.copy(operationalConsent = false, notificationPermission = false, paused = false, listenerConnected = true, whatsappBusinessInstalled = true),
            ok.copy(operationalConsent = true, notificationPermission = false, paused = true, listenerConnected = false, whatsappBusinessInstalled = false),
            ok.copy(operationalConsent = true, notificationPermission = false, paused = false, listenerConnected = true, whatsappBusinessInstalled = true),
            ok.copy(operationalConsent = false, notificationPermission = true, paused = true, listenerConnected = false, whatsappBusinessInstalled = false),
            ok.copy(operationalConsent = false, notificationPermission = true, paused = false, listenerConnected = true, whatsappBusinessInstalled = true),
            ok.copy(operationalConsent = true, notificationPermission = true, whatsappBusinessInstalled = true, paused = false, listenerConnected = false),
        )
        for (candidate in cases) {
            val expectedText = robotHeaderStatus(
                consent = candidate.operationalConsent,
                permission = candidate.notificationPermission,
                licensed = candidate.licensed,
                paused = candidate.paused,
                serviceBound = candidate.listenerConnected,
                whatsappBusinessInstalled = candidate.whatsappBusinessInstalled,
                androidSupported = candidate.androidSupported,
            ).statusText
            val banner = buildRobotBannerModel(candidate, bookingGapMessage = gap)
            assertEquals(RobotBannerKind.MISSING_ROBOT_SETUP, banner.kind)
            assertEquals(expectedText, banner.text)
            assertEquals(ClientesTextos.BOTAO_RESOLVER, banner.actionLabel)
            assertNull(banner.alertsOffText)
            assertNull(banner.alertsActionLabel)
        }

        // Controle: pausado de propósito com todos os pré-requisitos prontos continua em OFF, mesmo sem listener conectado.
        val pausedDisconnected = buildRobotBannerModel(ok.copy(paused = true, listenerConnected = false), bookingGapMessage = gap)
        assertEquals(RobotBannerKind.OFF, pausedDisconnected.kind)
        assertEquals("Robô desligado no WhatsApp", pausedDisconnected.text)
        assertEquals("Ligar", pausedDisconnected.actionLabel)

        // Precedência: sem licença ou Android sem suporte vencem os passos pendentes.
        assertEquals(
            RobotBannerKind.MISSING_ACTIVATION,
            buildRobotBannerModel(ok.copy(licensed = false, operationalConsent = false, notificationPermission = false)).kind,
        )
        assertEquals(
            RobotBannerKind.UNSUPPORTED_ANDROID,
            buildRobotBannerModel(ok.copy(androidSupported = false, operationalConsent = false, notificationPermission = false)).kind,
        )
    }

    @Test fun `Hoje robot banner asks to install WhatsApp Business regardless of paused or listener state once consent and permission are met`() {
        val gap = "Sem nenhum serviço ativo, o robô não consegue marcar horário."
        for (paused in listOf(false, true)) {
            for (connected in listOf(false, true)) {
                val candidate = ok.copy(
                    whatsappBusinessInstalled = false,
                    paused = paused,
                    listenerConnected = connected,
                )
                val banner = buildRobotBannerModel(candidate, bookingGapMessage = gap)
                assertEquals(
                    "paused=$paused connected=$connected deve pedir WhatsApp Business",
                    RobotBannerKind.MISSING_WHATSAPP_BUSINESS,
                    banner.kind,
                )
                assertEquals("Instale o WhatsApp Business para o robô responder", banner.text)
                assertEquals("Instalar", banner.actionLabel)
            }
        }
    }
}
