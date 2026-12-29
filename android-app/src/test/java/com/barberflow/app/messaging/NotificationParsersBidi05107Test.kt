package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.content.Context
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.Person as CompatPerson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Regressões do lote 0.5.107-parsers-bidi-label-nontext:
 * 1. `OperationalNotificationParser` normaliza `selfName` e `senderName` com `contactDisplayName` (bidi, NFD/NFC, NBSP)
 *    para autoria (`own`) e consistência de remetente anônimo (`anonymousName`).
 * 2. `OperationalNotificationParser.isNonTextBody` remove code points ignorados (preservando `U+20E3` e `rawBody`)
 *    e `U+FE0E`, e `isNonPersonalJid` alinha o filtro completo (sem preservar `U+20E3`).
 * 3. `OperationalNotificationParser` preserva `displayLabel` já visível quando mensagem posterior do mesmo peer vem sem nome.
 * 4. `NotificationParser` alinha `contactDisplayName`, `key`/`uri` de self (`style.user` e `EXTRA_MESSAGING_PERSON`),
 *    `hasVisibleBody`, `observation` e rejeição de múltiplos remetentes não-self em `style.messages`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NotificationParsersBidi05107Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val defaultSelf get() = person("Loja", key = "self")
    private val defaultPeer get() = person("Cliente", key = "peer")

    private fun person(name: String? = null, key: String? = null, uri: String? = null): Person =
        Person.Builder().apply {
            if (name != null) setName(name)
            if (key != null) setKey(key)
            if (uri != null) setUri(uri)
        }.build()

    private fun compatPerson(name: String? = null, key: String? = null, uri: String? = null): CompatPerson =
        CompatPerson.Builder().apply {
            if (name != null) setName(name)
            if (key != null) setKey(key)
            if (uri != null) setUri(uri)
        }.build()

    private fun message(body: String, at: Long, sender: Person? = defaultPeer): Notification.MessagingStyle.Message =
        Notification.MessagingStyle.Message(body, at, sender)

    private fun notification(
        messages: List<Notification.MessagingStyle.Message>,
        shortcut: String? = "chat-05107",
        user: Person = defaultSelf,
    ): Notification {
        val style = Notification.MessagingStyle(user).setGroupConversation(false)
        messages.forEach { style.addMessage(it) }
        return Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
    }

    private fun parseOperational(value: Notification): OperationalBatch? =
        OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, value)

    private fun requireOperational(value: Notification): OperationalBatch {
        val batch = parseOperational(value)
        assertNotNull("Esperava notificação operacional aceita", batch)
        return batch!!
    }

    // ---- 1. OperationalNotificationParser: selfName/senderName com bidi, NFD e NBSP ----

    @Test(timeout = 30_000)
    fun `operational normalizes bidi marks NFD and NBSP in selfName and senderName for own detection`() {
        val selfLrm = person("\u200EVocê")
        val customer = person("Maria")
        val replyPlain = person("Você")

        val batch = requireOperational(
            notification(
                messages = listOf(
                    message("Oi", 1_000L, customer),
                    message("Olá, já vou te atender", 2_000L, replyPlain),
                ),
                shortcut = "90873639526453@lid",
                user = selfLrm,
            ),
        )
        assertEquals("Maria", batch.displayLabel)
        assertEquals(listOf("Oi", "Olá, já vou te atender"), batch.events.map { it.body })
        assertEquals(listOf(false, true), batch.events.map { it.own })

        // Direção inversa: self limpo e fala própria cercada por marcas bidi/invisíveis, NFD e NBSP.
        val ownVariants = listOf(
            "\u200EVocê",
            "\u200F\u202A\u2066Voce\u0302\u2069\u202C\u200B\uFEFF",
            "\u00A0Você\u202F",
        )
        ownVariants.forEachIndexed { idx, variant ->
            val ownOnly = requireOperational(
                notification(
                    messages = listOf(message("Eco $idx", 3_000L + idx, person(variant))),
                    shortcut = "90873639526453@lid",
                    user = person("Você"),
                ),
            )
            assertEquals("Conversa", ownOnly.displayLabel)
            assertTrue("variante '$variant' deve ser reconhecida como própria", ownOnly.events.single().own)
        }

        // Espaços múltiplos/NBSP e NFD com self com chave + resposta própria sem chave.
        val keyedSelf = person("\u200EMinha\u00A0\u00A0Loja\u200F", key = "self")
        val spacedBatch = requireOperational(
            notification(
                messages = listOf(
                    message("Quero agendar", 4_000L, person("Carlos", key = "peer")),
                    message("Claro!", 5_000L, person("Minha Loja")),
                ),
                shortcut = "chat-spaced",
                user = keyedSelf,
            ),
        )
        assertEquals("Carlos", spacedBatch.displayLabel)
        assertEquals(listOf(false, true), spacedBatch.events.map { it.own })

        // Self apenas com marcas bidi/invisíveis continua falhando fechado para remetente anônimo.
        assertNull(
            parseOperational(
                notification(
                    messages = listOf(message("Oi", 6_000L, customer)),
                    shortcut = "90873639526453@lid",
                    user = person("\u200E\u200B\uFEFF"),
                ),
            ),
        )
    }

    @Test(timeout = 30_000)
    fun `operational mixed batch keeps same anonymous sender across bidi NFD and NBSP while rejecting distinct senders`() {
        val selfLrm = person("\u200EVocê")
        val mixed = requireOperational(
            notification(
                messages = listOf(
                    message("Oi", 1_000L, person("\u200EJo\u0061\u0303o\u00A0\u00A0Silva")),
                    message("Olá!", 2_000L, person("Você")),
                    message("Quero corte", 3_000L, person("João Silva\u200F")),
                ),
                shortcut = "90873639526453@lid",
                user = selfLrm,
            ),
        )
        assertEquals(listOf("Oi", "Olá!", "Quero corte"), mixed.events.map { it.body })
        assertEquals(listOf(false, true, false), mixed.events.map { it.own })

        // Dois remetentes anônimos distintos continuam recusados mesmo com marcas bidi.
        assertNull(
            parseOperational(
                notification(
                    messages = listOf(
                        message("Oi", 1_000L, person("\u200EAna")),
                        message("Oi também", 2_000L, person("Bia\u200F")),
                    ),
                    shortcut = "90873639526453@lid",
                    user = selfLrm,
                ),
            ),
        )

        // Remetente anônimo misturado com peer com chave continua recusado.
        assertNull(
            parseOperational(
                notification(
                    messages = listOf(
                        message("Oi", 1_000L, person("\u200EAna", key = "peer-ana")),
                        message("Oi 2", 2_000L, person("Ana")),
                    ),
                    shortcut = "90873639526453@lid",
                    user = selfLrm,
                ),
            ),
        )
    }

    // ---- 2. OperationalNotificationParser: isNonTextBody e isNonPersonalJid ----

    @Test(timeout = 30_000)
    fun `operational isNonTextBody handles VS15 keycap reactions fillers ZWJ tags and keeps rawBody and plain text intact`() {
        val nonTextCases = listOf(
            "Reagiu com 1\uFE0E\u20E3 a uma foto",
            "Reagiu com #\uFE0E\u20E3 ao vídeo",
            "Reacted *\uFE0E\u20E3 to a photo",
            "Reaccionó con 0\uFE0E\u20E3 a tu mensaje",
            "Reagiu com \u200D1\uFE0E\u20E3 a uma foto",
            "\u3164\uD83D\uDCF7 Foto",
            "\uFFA0\uD83C\uDFA5 Vídeo",
            "\u2800GIF",
            "\uDB40\uDC20\uD83D\uDCF7 Foto",
            "\u200D\uD83D\uDEAB Mensagem apagada",
            "\u3164\uD83D\uDEAB Esta mensagem foi apagada.",
            "\u200D\u3164Mensagem apagada",
            "\u200D\uD83D\uDEAB\uFE0E",
        )
        nonTextCases.forEachIndexed { idx, raw ->
            val event = requireOperational(notification(listOf(message(raw, 10_000L + idx)))).events.single()
            assertTrue("Esperava media=true para '$raw'", event.media)
            assertTrue("Esperava mediaFromBodyOnly=true para '$raw'", event.mediaFromBodyOnly)
            assertFalse(event.own)
            assertEquals("rawBody deve permanecer intacto", raw, event.body)
        }

        val plainTextCases = listOf(
            "1\uFE0E\u20E3",
            "Reagiu com 1 a uma foto",
            "\u200D\uD83D\uDEAB hoje não consigo ir",
            "\u3164\uD83D\uDEAB\uFE0E cancela o horário",
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67",
        )
        plainTextCases.forEachIndexed { idx, raw ->
            val event = requireOperational(notification(listOf(message(raw, 11_000L + idx)))).events.single()
            assertFalse("Texto comum '$raw' não pode virar mídia", event.media)
            assertFalse(event.mediaFromBodyOnly)
            assertEquals("rawBody deve permanecer intacto", raw, event.body)
        }

        // Fala própria com marcador precedido por ZWJ mantém o comportamento do ramo own.
        val ownForbidden = requireOperational(
            notification(listOf(message("\u200D\uD83D\uDEAB hoje não abrimos", 12_000L, defaultSelf))),
        ).events.single()
        assertTrue(ownForbidden.own)
        assertTrue(ownForbidden.media)
        assertTrue(ownForbidden.mediaFromBodyOnly)
        assertEquals("\u200D\uD83D\uDEAB hoje não abrimos", ownForbidden.body)
    }

    @Test(timeout = 30_000)
    fun `isNonPersonalJid rejects ZWJ fillers VS15 keycap and Unicode tags in both parsers`() {
        val maskedNonPersonalJids = listOf(
            "123@g\u200D.us",
            "123@g\u3164.us",
            "123@g\uFE0E.us",
            "123@g\u20E3.us",
            "123@g\uDB40\uDC20.us",
            "status@broad\u200Dcast",
            "120363@news\u3164letter",
        )
        for (jid in maskedNonPersonalJids) {
            assertTrue("Esperava isNonPersonalJid=true para '$jid'", OperationalNotificationParser.isNonPersonalJid(jid))
        }
        assertFalse(OperationalNotificationParser.isNonPersonalJid("90873639526453@lid"))
        assertFalse(OperationalNotificationParser.isNonPersonalJid("5534999990000@s.whatsapp.net"))

        val shortcutGroup = notification(listOf(message("oi", 1_000L)), shortcut = "123@g\u200D.us")
        assertNull(parseOperational(shortcutGroup))
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-jid", shortcutGroup, 1_000L),
        )

        val peerGroupKey = notification(listOf(message("oi", 1_000L, person("Cliente", key = "123@g\u200D.us"))))
        assertNull(parseOperational(peerGroupKey))
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-jid", peerGroupKey, 1_000L),
        )

        val selfBroadcastUri = notification(
            messages = listOf(message("oi", 1_000L)),
            user = person("Loja", uri = "wa:status@broad\u200Dcast"),
        )
        assertNull(parseOperational(selfBroadcastUri))
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-jid", selfBroadcastUri, 1_000L),
        )
    }

    // ---- 3. OperationalNotificationParser: preservação de displayLabel ----

    @Test(timeout = 30_000)
    fun `operational preserves earlier displayLabel when later message from same peer lacks visible name`() {
        val namelessVariants = listOf(
            person(name = null, key = "peer-1"),
            person(name = "   ", key = "peer-1"),
            person(name = "\u200B\u202E", key = "peer-1"),
            person(name = "\u3164\uFE0E", key = "peer-1"),
            person(name = "\u200B".repeat(160) + "Maria", key = "peer-1"),
        )
        namelessVariants.forEachIndexed { idx, secondSender ->
            val batch = requireOperational(
                notification(
                    messages = listOf(
                        message("Oi", 1_000L + idx * 10L, person("Maria Silva", key = "peer-1")),
                        message("Quero cortar", 2_000L + idx * 10L, secondSender),
                    ),
                ),
            )
            assertEquals("Variante $idx não pode sobrescrever rótulo anterior", "Maria Silva", batch.displayLabel)
            assertEquals(2, batch.events.size)
        }

        // Ordem inversa: 1ª sem nome, 2ª com nome visível atualiza para o nome visível.
        val laterNamed = requireOperational(
            notification(
                messages = listOf(
                    message("Oi", 1_000L, person(name = null, key = "peer-2")),
                    message("Tudo bem?", 2_000L, person("Carla", key = "peer-2")),
                ),
            ),
        )
        assertEquals("Carla", laterNamed.displayLabel)

        // Ambas sem nome visível mantêm o fallback inicial "Conversa".
        val bothNameless = requireOperational(
            notification(
                messages = listOf(
                    message("Oi", 1_000L, person(name = null, key = "peer-3")),
                    message("Tudo bem?", 2_000L, person("\u3164", key = "peer-3")),
                ),
            ),
        )
        assertEquals("Conversa", bothNameless.displayLabel)

        // Duas mensagens com nomes visíveis distintos mantêm a atualização para o mais recente.
        val renamed = requireOperational(
            notification(
                messages = listOf(
                    message("Oi", 1_000L, person("Maria", key = "peer-4")),
                    message("Oi 2", 2_000L, person("Maria Atualizada", key = "peer-4")),
                ),
            ),
        )
        assertEquals("Maria Atualizada", renamed.displayLabel)
    }

    // ---- 4. NotificationParser: bidi, key/uri, hasVisibleBody, múltiplos remetentes ----

    @Test(timeout = 30_000)
    fun `NotificationParser detects own sender by bidi normalized name key and uri and aligns observation`() {
        // Self com bidi/NFD/NBSP vs remetente limpo (e vice-versa).
        val bidiSelfPairs = listOf(
            "\u200EVocê" to "Você",
            "Você" to "\u200EVocê",
            "\u200FVoce\u0302\u200B" to "Você",
            "Minha\u00A0\u00A0Loja" to "Minha Loja",
        )
        bidiSelfPairs.forEachIndexed { idx, (selfName, senderName) ->
            val notif = notification(
                messages = listOf(message("teste salão em dia", 1_000L + idx, person(senderName))),
                user = person(selfName),
            )
            assertNull("par $idx deve ser recusado como próprio", NotificationParser.parse("com.whatsapp.w4b", "k-$idx", notif, 1_000L))
            val obs = NotificationParser.observation(notif, null)
            assertTrue("obs par $idx deve marcar próprio: sim ($obs)", obs.contains("próprio: sim"))
            assertTrue("obs par $idx deve marcar remetente ausente: não ($obs)", obs.contains("remetente ausente: não"))
        }

        // Mesmo Person.key com nome de exibição diferente (via EXTRA_MESSAGING_PERSON em API >= 28).
        val sameKeyOwn = notification(
            messages = listOf(message("teste salão em dia", 2_000L, person("Atendente", key = "self"))),
            user = person("Loja", key = "self"),
        )
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "k-key", sameKeyOwn, 2_000L))
        assertTrue(NotificationParser.observation(sameKeyOwn, null).contains("próprio: sim"))

        // Mesmo Person.uri com nome de exibição diferente.
        val sameUriOwn = notification(
            messages = listOf(message("teste salão em dia", 3_000L, person("Atendente", uri = "tel:+5534999990000"))),
            user = person("Loja", uri = "tel:+5534999990000"),
        )
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "k-uri", sameUriOwn, 3_000L))
        assertTrue(NotificationParser.observation(sameUriOwn, null).contains("próprio: sim"))

        // URI legada "name:" não pode causar falso match de self com remetente diferente.
        val nameUriPeer = notification(
            messages = listOf(message("teste salão em dia", 4_000L, person("Cliente", uri = "name:Loja"))),
            user = person("Loja", uri = "name:Loja"),
        )
        val parsedNameUri = NotificationParser.parse("com.whatsapp.w4b", "k-name-uri", nameUriPeer, 4_000L)
        assertNotNull(parsedNameUri)
        assertEquals("Cliente", parsedNameUri!!.sender)
        assertTrue(NotificationParser.observation(nameUriPeer, parsedNameUri).contains("próprio: não"))
    }

    @Test(timeout = 30_000)
    @Config(sdk = [26])
    fun `NotificationParser on API 26 matches self key and uri from compat style user`() {
        fun compatNotification(self: CompatPerson, sender: CompatPerson, body: String = "teste salão em dia"): Notification {
            val style = NotificationCompat.MessagingStyle(self)
                .setGroupConversation(false)
                .addMessage(body, 1_000L, sender)
            return NotificationCompat.Builder(context, "test")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setStyle(style)
                .build()
        }

        val sameKey = compatNotification(
            self = compatPerson("Loja", key = "self-26"),
            sender = compatPerson("Atendente", key = "self-26"),
        )
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "k-26-key", sameKey, 1_000L))
        assertTrue(NotificationParser.observation(sameKey, null).contains("próprio: sim"))

        val sameUri = compatNotification(
            self = compatPerson("Loja", uri = "tel:+5534999990000"),
            sender = compatPerson("Atendente", uri = "tel:+5534999990000"),
        )
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "k-26-uri", sameUri, 1_000L))
        assertTrue(NotificationParser.observation(sameUri, null).contains("próprio: sim"))

        val distinctPeer = compatNotification(
            self = compatPerson("\u200ELoja", key = "self-26"),
            sender = compatPerson("\u200ECliente\u200F", key = "peer-26"),
        )
        val parsed = NotificationParser.parse("com.whatsapp.w4b", "k-26-peer", distinctPeer, 1_000L)
        assertNotNull(parsed)
        assertEquals("Cliente", parsed!!.sender)
        assertTrue(NotificationParser.observation(distinctPeer, parsed).contains("próprio: não"))
    }

    @Test(timeout = 30_000)
    fun `NotificationParser rejects invisible-only body or sender and normalizes visible bidi sender`() {
        val invisibleValues = listOf("\u200B", "\u3164", "\u200D", "\uFE0E", "\uFE0F", "\u00A0\u202F", "\uDB40\uDC20")
        invisibleValues.forEachIndexed { idx, invisible ->
            val invisibleBody = notification(listOf(message(invisible, 1_000L + idx)))
            assertEquals(
                "corpo invisível índice $idx deve ser ignorado",
                LegacyParseOutcome.Ignored,
                NotificationParser.parseOutcome("com.whatsapp.w4b", "k-ib-$idx", invisibleBody, 1_000L),
            )

            val invisibleSender = notification(listOf(message("teste salão em dia", 2_000L + idx, person(invisible, key = "peer"))))
            assertEquals(
                "remetente invisível índice $idx deve ser ignorado",
                LegacyParseOutcome.Ignored,
                NotificationParser.parseOutcome("com.whatsapp.w4b", "k-is-$idx", invisibleSender, 2_000L),
            )
            val obs = NotificationParser.observation(invisibleSender, null)
            assertTrue("obs índice $idx deve marcar remetente ausente: sim ($obs)", obs.contains("remetente ausente: sim"))
            assertTrue("obs índice $idx deve marcar próprio: não ($obs)", obs.contains("próprio: não"))
        }

        val bidiCustomer = notification(
            listOf(message("teste salão em dia", 3_000L, person("\u200EMaria\u00A0\u00A0Silva\u200F", key = "peer"))),
        )
        val parsed = NotificationParser.parse("com.whatsapp.w4b", "k-bidi-ok", bidiCustomer, 3_000L)
        assertNotNull(parsed)
        assertEquals("Maria Silva", parsed!!.sender)
        assertEquals("teste salão em dia", parsed.body)
    }

    @Test(timeout = 30_000)
    fun `NotificationParser rejects multiple non-self senders while allowing same peer with own messages`() {
        // Dois peers distintos com chaves diferentes (mesmo nome de exibição).
        val twoKeyedPeers = notification(
            messages = listOf(
                message("oi", 1_000L, person("Cliente", key = "peer-1")),
                message("teste salão em dia", 2_000L, person("Cliente", key = "peer-2")),
            ),
        )
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-multi-key", twoKeyedPeers, 2_000L),
        )

        // Dois remetentes anônimos distintos.
        val twoAnonymousPeers = notification(
            messages = listOf(
                message("oi", 1_000L, person("Ana")),
                message("teste salão em dia", 2_000L, person("Bia")),
            ),
            user = person("Você"),
        )
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-multi-anon", twoAnonymousPeers, 2_000L),
        )

        // Mistura de peer com chave e remetente anônimo.
        val mixedKeyedAndAnon = notification(
            messages = listOf(
                message("oi", 1_000L, person("Ana", key = "peer-1")),
                message("teste salão em dia", 2_000L, person("Ana")),
            ),
        )
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-multi-mix", mixedKeyedAndAnon, 2_000L),
        )

        // Mensagem anterior com JID de grupo mascara última mensagem válida.
        val earlierGroupPeer = notification(
            messages = listOf(
                message("oi", 1_000L, person("Alguém", key = "123@g\u200D.us")),
                message("teste salão em dia", 2_000L, person("Cliente", key = "peer-1")),
            ),
        )
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-earlier-group", earlierGroupPeer, 2_000L),
        )

        // Mensagens próprias anteriores (null, mesma key sob apelido, nome bidi) + 1 único peer são aceitas.
        val ownAndSinglePeer = notification(
            messages = listOf(
                message("eco nulo", 1_000L, null),
                message("eco por chave", 1_500L, person("Atendente", key = "self")),
                message("eco por nome bidi", 1_800L, person("\u200ELoja")),
                message("oi", 2_000L, person("Maria", key = "peer-1")),
                message("teste salão em dia", 3_000L, person("Maria", key = "peer-1")),
            ),
            user = person("Loja", key = "self"),
        )
        val parsedOwnAndPeer = NotificationParser.parse("com.whatsapp.w4b", "k-ok-own", ownAndSinglePeer, 3_000L)
        assertNotNull(parsedOwnAndPeer)
        assertEquals("Maria", parsedOwnAndPeer!!.sender)
        assertEquals("teste salão em dia", parsedOwnAndPeer.body)

        // Mesmo remetente anônimo em 2 mensagens variando só em bidi/NFD continua aceito.
        val sameAnonBidi = notification(
            messages = listOf(
                message("oi", 1_000L, person("\u200EJo\u0061\u0303o")),
                message("teste salão em dia", 2_000L, person("João\u200F")),
            ),
            user = person("\u200EVocê"),
        )
        val parsedAnon = NotificationParser.parse("com.whatsapp.w4b", "k-ok-anon", sameAnonBidi, 2_000L)
        assertNotNull(parsedAnon)
        assertEquals("João", parsedAnon!!.sender)
        assertEquals("teste salão em dia", parsedAnon.body)
    }

    @Test(timeout = 30_000)
    fun `NotificationParser distinguishes homonymous peer with different key or uri from self and rejects multi-peer bypass`() {
        // Cliente homônimo com key diferente de self: é aceito como cliente e observation marca próprio: não.
        val homonymousByKey = notification(
            messages = listOf(message("teste salão em dia", 1_000L, person("Maria", key = "peer-maria"))),
            user = person("Maria", key = "self-maria"),
        )
        val parsedByKey = NotificationParser.parseOutcome("com.whatsapp.w4b", "k-hom-key", homonymousByKey, 1_000L)
        assertTrue("Cliente homônimo com key diferente deve ser aceito", parsedByKey is LegacyParseOutcome.Parsed)
        val keyMessage = (parsedByKey as LegacyParseOutcome.Parsed).message
        assertEquals("Maria", keyMessage.sender)
        assertEquals("teste salão em dia", keyMessage.body)
        assertTrue(NotificationParser.observation(homonymousByKey, keyMessage).contains("próprio: não"))

        // Cliente homônimo com uri diferente de self: também é aceito e observation marca próprio: não.
        val homonymousByUri = notification(
            messages = listOf(message("teste salão em dia", 2_000L, person("Maria", uri = "tel:+5534999990002"))),
            user = person("Maria", uri = "tel:+5534999990001"),
        )
        val parsedByUri = NotificationParser.parseOutcome("com.whatsapp.w4b", "k-hom-uri", homonymousByUri, 2_000L)
        assertTrue("Cliente homônimo com uri diferente deve ser aceito", parsedByUri is LegacyParseOutcome.Parsed)
        val uriMessage = (parsedByUri as LegacyParseOutcome.Parsed).message
        assertEquals("Maria", uriMessage.sender)
        assertTrue(NotificationParser.observation(homonymousByUri, uriMessage).contains("próprio: não"))

        // Múltiplos remetentes não-self onde um deles é homônimo de self mas tem key diferente: lote rejeitado.
        val multiPeerHomonymousFirst = notification(
            messages = listOf(
                message("oi", 3_000L, person("Maria", key = "peer-maria")),
                message("teste salão em dia", 4_000L, person("João", key = "peer-joao")),
            ),
            user = person("Maria", key = "self-maria"),
        )
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-hom-multi-1", multiPeerHomonymousFirst, 4_000L),
        )

        val multiPeerHomonymousLast = notification(
            messages = listOf(
                message("oi", 3_000L, person("João", key = "peer-joao")),
                message("teste salão em dia", 4_000L, person("Maria", key = "peer-maria")),
            ),
            user = person("Maria", key = "self-maria"),
        )
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-hom-multi-2", multiPeerHomonymousLast, 4_000L),
        )

        // Mesmo contorno via uri diferente de self também é rejeitado.
        val multiPeerHomonymousUri = notification(
            messages = listOf(
                message("oi", 3_000L, person("Maria", uri = "tel:+5534999990002")),
                message("teste salão em dia", 4_000L, person("João", uri = "tel:+5534999990003")),
            ),
            user = person("Maria", uri = "tel:+5534999990001"),
        )
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-hom-multi-uri", multiPeerHomonymousUri, 4_000L),
        )

        // Controle: fala própria sem key/uri com mesmo nome (com bidi) continua reconhecida como própria.
        val keylessOwnReply = notification(
            messages = listOf(message("teste salão em dia", 5_000L, person("\u200EMaria"))),
            user = person("Maria", key = "self-maria"),
        )
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-hom-keyless-own", keylessOwnReply, 5_000L),
        )
        assertTrue(NotificationParser.observation(keylessOwnReply, null).contains("próprio: sim"))
    }

    @Test(timeout = 30_000)
    fun `NotificationParser refuses name fallback when self has only uri and sender has only key`() {
        val selfUriOnly = person("Maria", uri = "tel:+5534999990001")
        val senderKeyOnly = person("Maria", key = "peer-maria")
        val crossUriKey = notification(
            messages = listOf(message("teste salão em dia", 1_000L, senderKeyOnly)),
            user = selfUriOnly,
        )
        val outcome = NotificationParser.parseOutcome("com.whatsapp.w4b", "k-cross-uri-key", crossUriKey, 1_000L)
        assertTrue("Remetente só com key e mesmo nome não pode virar próprio contra self só com uri", outcome is LegacyParseOutcome.Parsed)
        val parsed = (outcome as LegacyParseOutcome.Parsed).message
        assertEquals("Maria", parsed.sender)
        assertEquals("teste salão em dia", parsed.body)
        assertTrue(NotificationParser.observation(crossUriKey, parsed).contains("próprio: não"))
    }

    @Test(timeout = 30_000)
    fun `NotificationParser rejects homonymous sender when identity falls back to null on invalid or oversized key or uri`() {
        val self = person("Maria", key = "self-maria")
        val invalidHomonymousSenders = listOf(
            person("Maria", uri = "name:" + "a".repeat(1024)),
            person("Maria", key = ""),
            person("\u200EMaria", key = "   "),
            person("Maria", key = "k".repeat(1025)),
        )
        invalidHomonymousSenders.forEachIndexed { idx, sender ->
            val notif = notification(
                messages = listOf(message("teste salão em dia", 1_000L + idx, sender)),
                user = self,
            )
            assertEquals(
                "Homônimo inválido índice $idx deve ser recusado em modo fail-closed",
                LegacyParseOutcome.Ignored,
                NotificationParser.parseOutcome("com.whatsapp.w4b", "k-invalid-hom-$idx", notif, 1_000L),
            )
            assertTrue(NotificationParser.observation(notif, null).contains("próprio: não"))
        }

        // Controle: quando self não tem displayName visível (null), remetente sem identidade continua Parsed.
        val blankSelfNotif = notification(
            messages = listOf(message("teste salão em dia", 2_000L, person("Cliente"))),
            user = person("   "),
        )
        val blankSelfOutcome = NotificationParser.parseOutcome("com.whatsapp.w4b", "k-blank-self", blankSelfNotif, 2_000L)
        assertTrue("self sem displayName visível deve continuar aceitando remetente distinto", blankSelfOutcome is LegacyParseOutcome.Parsed)
        assertEquals("Cliente", (blankSelfOutcome as LegacyParseOutcome.Parsed).message.sender)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34])
    fun `NotificationParser on API 34 matches self key via EXTRA_MESSAGING_PERSON and ignores wrong parcelable type`() {
        val sameKeyOwn = notification(
            messages = listOf(message("teste salão em dia", 1_000L, person("Atendente", key = "self"))),
            user = person("Loja", key = "self"),
        )
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-34-own", sameKeyOwn, 1_000L),
        )
        assertTrue(NotificationParser.observation(sameKeyOwn, null).contains("próprio: sim"))

        val wrongPersonType = notification(
            messages = listOf(message("teste salão em dia", 1_000L, defaultPeer)),
        ).apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Uri.parse("https://example.com/not-a-person"))
        }
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-34-wrong", wrongPersonType, 1_000L),
        )
    }
}
