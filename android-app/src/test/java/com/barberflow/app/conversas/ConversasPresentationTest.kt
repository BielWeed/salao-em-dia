package com.barberflow.app.conversas

import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.messaging.isAndroidSupportedForRobot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversasPresentationTest {

    @Test
    fun `avatarInitial extracts first uppercase letter ignoring leading spaces and symbols`() {
        assertEquals("L", avatarInitial("Lucas"))
        assertEquals("A", avatarInitial("  ana maria"))
        assertEquals("É", avatarInitial("élder"))
        assertEquals("J", avatarInitial("✂️ João"))
        assertEquals("5", avatarInitial("+55 11 99999-0000"))
        assertEquals("?", avatarInitial(""))
        assertEquals("?", avatarInitial("   "))
        assertEquals("?", avatarInitial("✂️🔥"))
    }

    @Test
    fun `avatarColorIndex and avatarColorsFor are stable case-insensitive and always in bounds`() {
        val lucas1 = avatarColorIndex("Lucas")
        val lucas2 = avatarColorIndex("  lucas  ")
        val lucas3 = avatarColorIndex("LUCAS")
        assertEquals(lucas1, lucas2)
        assertEquals(lucas1, lucas3)
        assertEquals(avatarColorsFor("Lucas"), avatarColorsFor("lucas"))

        val samples = listOf(
            "",
            "   ",
            "Lucas",
            "Rafael",
            "João Pedro",
            "Maria Clara",
            "Carlos Eduardo",
            "Ana",
            "Bruno",
            "Thiago",
            "polygenelubricants", // gera hashCode Int.MIN_VALUE em JVM
            "Contato muito longo com acentuação çãõéíóú",
        )
        val seenIndices = mutableSetOf<Int>()
        for (name in samples) {
            val idx = avatarColorIndex(name)
            assertTrue("Índice fora do intervalo para '$name': $idx", idx in CONVERSAS_AVATAR_PALETTE.indices)
            assertNotNull(avatarColorsFor(name))
            seenIndices += idx
        }
        assertTrue("Paleta deve distribuir cores diferentes entre nomes variados", seenIndices.size >= 3)
    }

    @Test
    fun `formatLastMessageRelative formats human relative times and hides missing or invalid timestamps`() {
        val now = 1_765_900_000_000L // 2025-12-16
        assertNull(formatLastMessageRelative(0L, now))
        assertNull(formatLastMessageRelative(-100L, now))
        assertNull(formatLastMessageRelative(400L, now)) // timestamp sintético antigo (1970)
        assertNull(formatLastMessageRelative(now + 10 * 60_000L, now)) // futuro absurdo

        assertEquals("Última mensagem agora", formatLastMessageRelative(now + 60_000L, now)) // leve folga de relógio
        assertEquals("Última mensagem agora", formatLastMessageRelative(now - 30_000L, now))
        assertEquals("Última mensagem há 1 min", formatLastMessageRelative(now - 60_000L, now))
        assertEquals("Última mensagem há 5 min", formatLastMessageRelative(now - 5 * 60_000L, now))
        assertEquals("Última mensagem há 59 min", formatLastMessageRelative(now - 59 * 60_000L, now))
        assertEquals("Última mensagem há 1 h", formatLastMessageRelative(now - 60 * 60_000L, now))
        assertEquals("Última mensagem há 4 h", formatLastMessageRelative(now - 4 * 3_600_000L, now))
        assertEquals("Última mensagem ontem", formatLastMessageRelative(now - 24 * 3_600_000L, now))
        assertEquals("Última mensagem ontem", formatLastMessageRelative(now - 36 * 3_600_000L, now))
        assertEquals("Última mensagem há 3 dias", formatLastMessageRelative(now - 3 * 86_400_000L, now))
        assertEquals("Última mensagem há 1 mês", formatLastMessageRelative(now - 35L * 86_400_000L, now))
        assertEquals("Última mensagem há 2 meses", formatLastMessageRelative(now - 70L * 86_400_000L, now))
        assertNull(formatLastMessageRelative(now - 400L * 86_400_000L, now))
    }

    @Test
    fun `summarizeConversationStates counts robot owner and needsYou while excluding blocked`() {
        val bindings = listOf(
            MessagingBindingEntity("wa:1", "Lucas", "c1", paused = false, lastSeenAt = 1000),
            MessagingBindingEntity("wa:2", "Pedro", "c2", paused = false, lastSeenAt = 900),
            MessagingBindingEntity("wa:3", "Rafael", "c3", paused = true, lastSeenAt = 800),
            MessagingBindingEntity("wa:4", "Bot", "c4", paused = true, lastSeenAt = 700, invalidStreak = 3),
            MessagingBindingEntity("wa:5", "Carlos", "c5", paused = false, lastSeenAt = 600),
            MessagingBindingEntity("wa:6", "Spam", null, paused = true, lastSeenAt = 500, blocked = true),
        )
        val sessions = mapOf(
            "wa:5" to ConversationSessionEntity(
                conversationId = "wa:5",
                clientId = "c5",
                step = "HUMAN",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = true,
                updatedAt = 600,
                bookingKey = "bk5",
            ),
        )

        val counts = summarizeConversationStates(bindings, sessions)
        assertEquals(ConversasSummaryCounts(robotActive = 2, ownerTookOver = 1, needsYou = 2), counts)
        assertEquals(ConversasSummaryCounts(0, 0, 0), summarizeConversationStates(emptyList(), emptyMap()))
    }

    @Test
    fun `robotHeaderStatus covers on paused disconnected and missing prerequisites`() {
        val on = robotHeaderStatus(consent = true, permission = true, licensed = true, paused = false, serviceBound = true)
        assertEquals("Respondendo quem escrever", on.statusText)
        assertEquals(RobotHeaderTone.ON, on.tone)
        assertFalse(on.showSetupButton)

        val paused = robotHeaderStatus(consent = true, permission = true, licensed = true, paused = true, serviceBound = true)
        assertEquals("Pausado — ninguém recebe resposta", paused.statusText)
        assertEquals(RobotHeaderTone.PAUSED, paused.tone)
        assertFalse(paused.showSetupButton)

        val disconnected = robotHeaderStatus(consent = true, permission = true, licensed = true, paused = false, serviceBound = false)
        assertEquals(RobotHeaderTone.ATTENTION, disconnected.tone)
        assertTrue(disconnected.showSetupButton)

        val missingSetup = robotHeaderStatus(consent = false, permission = false, licensed = false, paused = true, serviceBound = false)
        assertEquals(RobotHeaderTone.ATTENTION, missingSetup.tone)
        assertTrue(missingSetup.showSetupButton)
        assertTrue(missingSetup.statusText.contains("Ligar o robô"))

        val missingLicense = robotHeaderStatus(consent = true, permission = true, licensed = false, paused = true, serviceBound = true)
        assertEquals(RobotHeaderTone.ATTENTION, missingLicense.tone)
        assertTrue(missingLicense.showSetupButton)
        assertTrue(missingLicense.statusText.contains("ativar", ignoreCase = true))
    }

    @Test
    fun `evaluateConversationsRobotSwitch disables switch without prerequisites and offers explicit force pause when unpaused`() {
        val active = evaluateConversationsRobotSwitch(consent = true, permission = true, licensed = true, paused = false)
        assertEquals(RobotMasterSwitchState(robotOn = true, switchEnabled = true, canForcePause = false), active)

        val pausedReady = evaluateConversationsRobotSwitch(consent = true, permission = true, licensed = true, paused = true)
        assertEquals(RobotMasterSwitchState(robotOn = false, switchEnabled = true, canForcePause = false), pausedReady)

        // Sem pré-requisitos e pausado: switch desligado e desabilitado, sem botão extra.
        val pausedMissingPrereq = evaluateConversationsRobotSwitch(consent = false, permission = true, licensed = true, paused = true)
        assertEquals(RobotMasterSwitchState(robotOn = false, switchEnabled = false, canForcePause = false), pausedMissingPrereq)

        // Sem pré-requisitos e NÃO pausado: switch desligado e DESABILITADO, mas oferece "Pausar robô agora".
        for (state in listOf(
            evaluateConversationsRobotSwitch(consent = false, permission = true, licensed = true, paused = false),
            evaluateConversationsRobotSwitch(consent = true, permission = false, licensed = true, paused = false),
            evaluateConversationsRobotSwitch(consent = true, permission = true, licensed = false, paused = false),
            evaluateConversationsRobotSwitch(consent = false, permission = false, licensed = false, paused = false),
        )) {
            assertEquals(RobotMasterSwitchState(robotOn = false, switchEnabled = false, canForcePause = true), state)
        }
    }

    @Test
    fun `evaluateConversationsRobotSwitch keeps switch off and offers force pause when service is disconnected`() {
        val disconnectedUnpaused = evaluateConversationsRobotSwitch(
            consent = true,
            permission = true,
            licensed = true,
            paused = false,
            serviceBound = false,
        )
        assertEquals(
            RobotMasterSwitchState(robotOn = false, switchEnabled = false, canForcePause = true),
            disconnectedUnpaused,
        )

        val disconnectedPaused = evaluateConversationsRobotSwitch(
            consent = true,
            permission = true,
            licensed = true,
            paused = true,
            serviceBound = false,
        )
        assertEquals(
            RobotMasterSwitchState(robotOn = false, switchEnabled = true, canForcePause = false),
            disconnectedPaused,
        )

        val connectedActive = evaluateConversationsRobotSwitch(
            consent = true,
            permission = true,
            licensed = true,
            paused = false,
            serviceBound = true,
        )
        assertEquals(
            RobotMasterSwitchState(robotOn = true, switchEnabled = true, canForcePause = false),
            connectedActive,
        )
    }

    @Test
    fun `safeConversationName never leaks technical ids and formats confirmation copy`() {
        val confirmedClient = ClientEntity("c1", "Lucas", "", nameConfirmed = true)
        val unconfirmedClient = ClientEntity("c2", "Contato Auto", "", nameConfirmed = false)

        val withConfirmed = MessagingBindingEntity("wa:abc", "Lucas Zap", "c1", paused = false, lastSeenAt = 100)
        assertEquals("Lucas", safeConversationName(withConfirmed, confirmedClient))

        val withLabel = MessagingBindingEntity("wa:abc", "Bot Externo", "c2", paused = true, lastSeenAt = 100)
        assertEquals("Bot Externo", safeConversationName(withLabel, unconfirmedClient))

        val withTechnicalLabel = MessagingBindingEntity("wa:abc", "wa:123456", null, paused = false, lastSeenAt = 100)
        assertEquals("Contato", safeConversationName(withTechnicalLabel, null))

        assertEquals("Bloquear Rafael?", blockConfirmationTitle("Rafael"))
        assertEquals(
            "O robô não vai mais responder essa pessoa. Você pode desbloquear depois.",
            BLOCK_CONFIRMATION_MESSAGE,
        )
        assertEquals("1 pessoa bloqueada", blockedCountSubtitle(1))
        assertEquals("3 pessoas bloqueadas", blockedCountSubtitle(3))
    }

    @Test
    fun `summarizeConversationStates includes shared client conversations in needsYou and ignores blocked duplicates`() {
        val bindings = listOf(
            MessagingBindingEntity("wa:1", "Carlos", "c1", paused = false, lastSeenAt = 500),
            MessagingBindingEntity("wa:2", "João", "c1", paused = true, lastSeenAt = 400),
            MessagingBindingEntity("wa:3", "Lucas", "c2", paused = false, lastSeenAt = 300),
            MessagingBindingEntity("wa:4", "Spam", "c2", paused = true, lastSeenAt = 200, blocked = true),
        )
        val counts = summarizeConversationStates(bindings, emptyMap())
        assertEquals(ConversasSummaryCounts(robotActive = 1, ownerTookOver = 0, needsYou = 2), counts)
    }

    @Test
    fun `safeContactName safeClientName and separate confirmation copy never leak technical ids`() {
        val client = ClientEntity("c1", "Carlos", "", nameConfirmed = true)
        val binding = MessagingBindingEntity("wa:abc", "João Zap", "c1", paused = false, lastSeenAt = 100)
        assertEquals("João Zap", safeContactName(binding, client))
        assertEquals("Carlos", safeClientName(client))
        assertEquals("Separar João Zap do cadastro Carlos?", separateConfirmationTitle("João Zap", "Carlos"))
        assertEquals(
            "Os horários continuam no cadastro Carlos. Na próxima mensagem, o robô pergunta o nome dessa pessoa e cria um cadastro novo para ela.",
            separateConfirmationMessage("Carlos"),
        )
        assertEquals(
            "Duas conversas estão no mesmo cliente. Toque em ⋮ e escolha \"Separar\" numa delas.",
            SHARED_CLIENT_CARD_MESSAGE,
        )

        val technicalBinding = MessagingBindingEntity("wa:abc", "wa:999999", "c1", paused = false, lastSeenAt = 100)
        assertEquals("Carlos", safeContactName(technicalBinding, client))
        assertEquals("Contato", safeContactName(technicalBinding, null))
        assertEquals("atual", safeClientName(null))
    }

    @Test
    fun `checking state stays neutral and disables switch and force pause before first status read`() {
        val switchState = evaluateConversationsRobotSwitch(
            consent = true,
            permission = true,
            licensed = false,
            paused = false,
            serviceBound = true,
            statusRead = false,
        )
        assertEquals(
            RobotMasterSwitchState(robotOn = false, switchEnabled = false, canForcePause = false),
            switchState,
        )

        val header = robotHeaderStatus(
            consent = true,
            permission = true,
            licensed = false,
            paused = false,
            serviceBound = true,
            statusRead = false,
        )
        assertEquals("Conferindo…", header.statusText)
        assertEquals(RobotHeaderTone.CHECKING, header.tone)
        assertFalse(header.showSetupButton)
    }

    @Test
    fun `missing WhatsApp Business disables robot switch and shows install warning in header`() {
        val header = robotHeaderStatus(
            consent = true,
            permission = true,
            licensed = true,
            paused = false,
            serviceBound = true,
            whatsappBusinessInstalled = false,
        )
        assertEquals("Instale o WhatsApp Business para o robô responder.", header.statusText)
        assertEquals(RobotHeaderTone.ATTENTION, header.tone)
        assertTrue(header.showSetupButton)

        val unpaused = evaluateConversationsRobotSwitch(
            consent = true,
            permission = true,
            licensed = true,
            paused = false,
            serviceBound = true,
            whatsappBusinessInstalled = false,
        )
        assertEquals(RobotMasterSwitchState(robotOn = false, switchEnabled = false, canForcePause = true), unpaused)

        val paused = evaluateConversationsRobotSwitch(
            consent = true,
            permission = true,
            licensed = true,
            paused = true,
            serviceBound = true,
            whatsappBusinessInstalled = false,
        )
        assertEquals(RobotMasterSwitchState(robotOn = false, switchEnabled = false, canForcePause = false), paused)
    }

    @Test
    fun `unsupported android disables robot switch hides setup button and shows android 9 requirement message`() {
        for (sdk in listOf(26, 27)) {
            val supported = isAndroidSupportedForRobot(sdk)
            assertFalse(supported)

            for (paused in listOf(false, true)) {
                val header = robotHeaderStatus(
                    consent = true,
                    permission = true,
                    licensed = true,
                    paused = paused,
                    serviceBound = true,
                    whatsappBusinessInstalled = true,
                    androidSupported = supported,
                )
                assertEquals(UNSUPPORTED_ANDROID_ROBOT_MESSAGE, header.statusText)
                assertEquals(RobotHeaderTone.ATTENTION, header.tone)
                assertFalse(header.showSetupButton)

                val switchState = evaluateConversationsRobotSwitch(
                    consent = true,
                    permission = true,
                    licensed = true,
                    paused = paused,
                    serviceBound = true,
                    whatsappBusinessInstalled = true,
                    androidSupported = supported,
                )
                assertEquals(
                    RobotMasterSwitchState(
                        robotOn = false,
                        switchEnabled = false,
                        canForcePause = !paused,
                    ),
                    switchState,
                )
            }
        }

        val supported28 = isAndroidSupportedForRobot(28)
        assertTrue(supported28)
        val header28 = robotHeaderStatus(
            consent = true,
            permission = true,
            licensed = true,
            paused = false,
            serviceBound = true,
            androidSupported = supported28,
        )
        assertEquals(RobotHeaderTone.ON, header28.tone)
        assertEquals("Respondendo quem escrever", header28.statusText)
    }

    @Test
    fun `summarizeConversationStates counts expired pauses as robotActive instead of ownerTookOver or needsYou`() {
        val t0 = 1_700_000_000_000L
        val bindings = listOf(
            MessagingBindingEntity("wa:1", "Dono", "c1", paused = true, lastSeenAt = t0, pausedAt = t0),
            MessagingBindingEntity("wa:2", "Cota", "c2", paused = true, lastSeenAt = t0, invalidStreak = 3, pausedAt = t0),
            MessagingBindingEntity("wa:3", "Permanente", "c3", paused = true, lastSeenAt = t0, pausedAt = 0L),
            MessagingBindingEntity("wa:4", "Esperando", "c4", paused = false, lastSeenAt = t0, pausedAt = 0L),
        )
        val sessions = mapOf(
            "wa:4" to ConversationSessionEntity("wa:4", "c4", "HUMAN", null, null, null, null, false, t0, "k4"),
        )

        assertEquals(
            ConversasSummaryCounts(robotActive = 0, ownerTookOver = 2, needsYou = 2),
            summarizeConversationStates(bindings, sessions, now = t0 + PAUSE_AUTO_RESUME_MS - 1L),
        )
        assertEquals(
            ConversasSummaryCounts(robotActive = 2, ownerTookOver = 1, needsYou = 1),
            summarizeConversationStates(bindings, sessions, now = t0 + PAUSE_AUTO_RESUME_MS),
        )
    }

    @Test
    fun `avatarInitial normalizes NFD decomposed accented letters before extracting initial`() {
        assertEquals("É", avatarInitial("e\u0301rico"))
        assertEquals("É", avatarInitial("  e\u0301lder"))
        assertEquals("É", avatarInitial("✂️ e\u0301rico"))
        assertEquals("Ç", avatarInitial("c\u0327arlos"))
        assertEquals("?", avatarInitial("\u0301"))
    }

    @Test
    fun `safeConversationName safeContactName and safeClientName strip bidi and invisible marks and fall back when empty or technical`() {
        val bidiMarksOnly = "\u200B\u200C\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069\uFEFF   "
        val rloClient = ClientEntity("c1", "\u202Eevil\u202C", "", nameConfirmed = true)
        val invisibleConfirmed = ClientEntity("c2", bidiMarksOnly, "", nameConfirmed = true)
        val unconfirmedLabelFallback = ClientEntity("c3", "  \u2066Ana\u2069  ", "", nameConfirmed = false)
        val maskedTechnicalClient = ClientEntity("c4", "\u200Bwa:123456", "", nameConfirmed = true)
        val zwjEmojiName = "Ana \uD83D\uDC69\u200D\uD83D\uDCBB"
        val zwjClient = ClientEntity("c5", zwjEmojiName, "", nameConfirmed = true)
        val zwjOnlyClient = ClientEntity("c6", "\u200D", "", nameConfirmed = true)
        val zwjTechnicalClient = ClientEntity("c7", "w\u200Da:123", "", nameConfirmed = true)

        val binding = MessagingBindingEntity("wa:1", "\u202ERótulo\u200B", "c1", paused = false, lastSeenAt = 100)
        assertEquals("evil", safeConversationName(binding, rloClient))
        assertEquals("Rótulo", safeContactName(binding, rloClient))
        assertEquals("evil", safeClientName(rloClient))

        assertEquals("Rótulo", safeConversationName(binding, invisibleConfirmed))
        assertEquals("Ana", safeConversationName(MessagingBindingEntity("wa:2", bidiMarksOnly, "c3", paused = false, lastSeenAt = 100), unconfirmedLabelFallback))
        assertEquals("Contato", safeConversationName(MessagingBindingEntity("wa:3", bidiMarksOnly, null, paused = false, lastSeenAt = 100), null))
        assertEquals("Contato", safeContactName(MessagingBindingEntity("wa:4", bidiMarksOnly, null, paused = false, lastSeenAt = 100), null))
        assertEquals("atual", safeClientName(invisibleConfirmed))

        assertEquals("Rótulo", safeConversationName(binding, maskedTechnicalClient))
        assertEquals("Contato", safeConversationName(MessagingBindingEntity("wa:5", "\u202Ewa:999", null, paused = false, lastSeenAt = 100), null))
        assertEquals("atual", safeClientName(maskedTechnicalClient))

        assertEquals(zwjEmojiName, safeConversationName(binding, zwjClient))
        assertEquals(zwjEmojiName, safeContactName(MessagingBindingEntity("wa:6", "\u200B$zwjEmojiName\u202E", null, paused = false, lastSeenAt = 100), null))
        assertEquals(zwjEmojiName, safeClientName(zwjClient))
        assertEquals("Contato", safeConversationName(MessagingBindingEntity("wa:7", "\u200D", null, paused = false, lastSeenAt = 100), null))
        assertEquals("atual", safeClientName(zwjOnlyClient))
        assertEquals("Rótulo", safeConversationName(binding, zwjTechnicalClient))
        assertEquals("Contato", safeConversationName(MessagingBindingEntity("wa:8", "w\u200Da:123", null, paused = false, lastSeenAt = 100), null))
        assertEquals("atual", safeClientName(zwjTechnicalClient))
    }

    @Test
    fun `safeConversationName safeContactName and safeClientName convert control whitespace into spaces instead of joining words`() {
        for (sep in listOf("\t", "\n", "\r", "\u000B", "\u000C", "\u0085", "\r\n")) {
            val client = ClientEntity("c-ws", "Ana${sep}Silva", "", nameConfirmed = true)
            val binding = MessagingBindingEntity("wa:ws", "Ana${sep}Silva", "c-ws", paused = false, lastSeenAt = 100)
            assertEquals("Ana Silva", safeConversationName(binding, client))
            assertEquals("Ana Silva", safeContactName(binding, client))
            assertEquals("Ana Silva", safeClientName(client))

            val onlyWsBinding = MessagingBindingEntity("wa:only", sep, null, paused = false, lastSeenAt = 100)
            assertEquals("Contato", safeConversationName(onlyWsBinding, null))
            assertEquals("Contato", safeContactName(onlyWsBinding, null))
            if (sep.isNotBlank()) {
                val onlyWsClient = ClientEntity("c-only", sep, "", nameConfirmed = true)
                assertEquals("atual", safeClientName(onlyWsClient))
            }
            val ctrlWsClient = ClientEntity("c-only-ctrl", "\u0000$sep", "", nameConfirmed = true)
            assertEquals("atual", safeClientName(ctrlWsClient))

            val paddedClient = ClientEntity("c-pad", "$sep  Ana$sep", "", nameConfirmed = true)
            assertEquals("Ana", safeClientName(paddedClient))

            val maskedWaBinding = MessagingBindingEntity("wa:masked", "${sep}wa:123456", null, paused = false, lastSeenAt = 100)
            assertEquals("Contato", safeConversationName(maskedWaBinding, null))
            assertEquals("Contato", safeContactName(maskedWaBinding, null))
            assertEquals("atual", safeClientName(ClientEntity("c-wa", "${sep}wa:123456", "", nameConfirmed = true)))
        }

        val combinedClient = ClientEntity("c-mix", "Ana\u0000\t\n\u000B\u000C\r\u0085Silva", "", nameConfirmed = true)
        val combinedBinding = MessagingBindingEntity("wa:mix", "Ana\u200B\nSilva", "c-mix", paused = false, lastSeenAt = 100)
        assertEquals("Ana Silva", safeConversationName(combinedBinding, combinedClient))
        assertEquals("Ana Silva", safeContactName(combinedBinding, combinedClient))
        assertEquals("Ana Silva", safeClientName(combinedClient))
    }

    @Test(timeout = 30_000)
    fun `safe names convert unicode line and paragraph separators to spaces and fall back when empty or technical`() {
        for (sep in listOf("\u2028", "\u2029")) {
            val client = ClientEntity("c-ls", "Ana${sep}Silva", "", nameConfirmed = true)
            val binding = MessagingBindingEntity("wa:ls", "Ana${sep}Silva", "c-ls", paused = false, lastSeenAt = 100)
            assertEquals("Ana Silva", safeConversationName(binding, client))
            assertEquals("Ana Silva", safeContactName(binding, client))
            assertEquals("Ana Silva", safeClientName(client))

            val onlySepBinding = MessagingBindingEntity("wa:ls-only", "$sep  $sep", null, paused = false, lastSeenAt = 100)
            val onlySepClient = ClientEntity("c-ls-only", "\u0000$sep", "", nameConfirmed = true)
            assertEquals("Contato", safeConversationName(onlySepBinding, null))
            assertEquals("Contato", safeContactName(onlySepBinding, null))
            assertEquals("atual", safeClientName(onlySepClient))

            val maskedWaBinding = MessagingBindingEntity("wa:ls-wa", "${sep}wa:123456", null, paused = false, lastSeenAt = 100)
            val maskedWaClient = ClientEntity("c-ls-wa", "${sep}WA:123456", "", nameConfirmed = true)
            assertEquals("Contato", safeConversationName(maskedWaBinding, null))
            assertEquals("Contato", safeContactName(maskedWaBinding, null))
            assertEquals("atual", safeClientName(maskedWaClient))
        }
    }

    @Test(timeout = 30_000)
    fun `safe names reject variation selectors fillers and supplementary format tags while preserving valid emojis and pt-BR accents`() {
        val ignoredTokens = listOf(
            "\uFE0E",
            "\uFE0F",
            "\uFE0F\u20E3",
            "\u20E3",
            "\u034F",
            "\u115F",
            "\u1160",
            "\u17B4",
            "\u17B5",
            "\u180E",
            "\u2800",
            "\u3164",
            "\uFFA0",
            "\u2061",
            "\u2062",
            "\u2063",
            "\u2064",
            "\uDB40\uDC01", // U+E0001 Language Tag (Cf)
            "\uDB40\uDC61\uDB40\uDC7F", // U+E0061 + U+E007F Cancel Tag (Cf)
        )
        for ((idx, token) in ignoredTokens.withIndex()) {
            val emptyBinding = MessagingBindingEntity("wa:ign-$idx", token, null, paused = false, lastSeenAt = 100)
            val emptyClient = ClientEntity("c-ign-$idx", token, "", nameConfirmed = true)
            assertEquals("Contato", safeConversationName(emptyBinding, null))
            assertEquals("Contato", safeContactName(emptyBinding, null))
            assertEquals("atual", safeClientName(emptyClient))

            val maskedInside = "w${token}a:123456"
            val maskedLead = "${token}WA:987654"
            for (masked in listOf(maskedInside, maskedLead)) {
                val waBinding = MessagingBindingEntity("wa:mask-$idx", masked, null, paused = false, lastSeenAt = 100)
                val waClient = ClientEntity("c-mask-$idx", masked, "", nameConfirmed = true)
                assertEquals("Contato", safeConversationName(waBinding, null))
                assertEquals("Contato", safeContactName(waBinding, null))
                assertEquals("atual", safeClientName(waClient))
            }
        }

        // Nomes válidos com emojis (VS-16, keycap, ZWJ) e acentuação PT-BR continuam intactos no retorno.
        val preservedNames = listOf(
            "Ana \u2702\uFE0F",
            "Combo 1\uFE0F\u20E3",
            "Ana \uD83D\uDC69\u200D\uD83D\uDCBB",
            "Érica Conceição Çãõ",
        )
        for ((idx, valid) in preservedNames.withIndex()) {
            val client = ClientEntity("c-ok-$idx", valid, "", nameConfirmed = true)
            val binding = MessagingBindingEntity("wa:ok-$idx", valid, client.id, paused = false, lastSeenAt = 100)
            assertEquals(valid, safeConversationName(binding, client))
            assertEquals(valid, safeContactName(binding, client))
            assertEquals(valid, safeClientName(client))
        }
    }
}
