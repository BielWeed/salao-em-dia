package com.barberflow.app.messaging

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.UserHandle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowPendingIntent

/** Robolectric 4.14 does not shadow this Binder-backed PendingIntent method. */
@Implements(PendingIntent::class)
class OperationalPendingIntentShadow : ShadowPendingIntent() {
    @Implementation fun getCreatorUserHandle(): UserHandle = android.os.Process.myUserHandle()
    var suppliedContext: Context? = null
    @Implementation
    public override fun send(context: Context?, code: Int, intent: Intent?) {
        suppliedContext = checkNotNull(context)
        super.send(context, code, intent)
        afterSend?.invoke()
    }

    /** Falha do Android depois de entregar. Quem usa limpa no fim do teste. */
    companion object {
        @Volatile var afterSend: (() -> Unit)? = null
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class OperationalNotificationParserTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val self get() = person("Loja", "self")
    private val peer get() = person("Cliente", "peer")
    private fun person(name: String, key: String? = null, uri: String? = null): Person =
        Person.Builder().setName(name).setKey(key).setUri(uri).build()
    private fun message(body: String, at: Long, sender: Person? = peer) = Notification.MessagingStyle.Message(body, at, sender)
    private fun notification(
        messages: List<Notification.MessagingStyle.Message> = listOf(message("oi", 1000)),
        shortcut: String? = "chat", group: Boolean = false, user: Person = self,
    ): Notification {
        val style = Notification.MessagingStyle(user).setGroupConversation(group)
        messages.forEach { style.addMessage(it) }
        return Notification.Builder(context, "test").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut).setStyle(style).build()
    }
    private fun parse(value: Notification, profile: Long = 7, pkg: String = "com.whatsapp.w4b") =
        OperationalNotificationParser.parse(pkg, profile, value)
    private fun requireBatch(value: Notification, profile: Long = 7): OperationalBatch {
        val parsed = parse(value, profile)
        assertNotNull("Expected eligible operational notification", parsed)
        return parsed!!
    }

    @Test fun `ordered batch includes own messages without treating them as inbound`() {
        val result = requireBatch(notification(listOf(message("terceiro", 3000), message("primeiro", 1000),
            message("resposta", 2000, null), message("manual", 2000, self))))
        assertEquals(listOf("primeiro", "resposta", "manual", "terceiro"), result.events.map { it.body })
        assertEquals(listOf(false, true, true, false), result.events.map { it.own })
        assertTrue(result.identityHash.matches(Regex("wa:[a-f0-9]{64}")))
        assertEquals(OperationalIdentitySource.SHORTCUT, result.identitySource)
    }

    @Test fun `display name changes do not change conversation or event identity`() {
        val first = requireBatch(notification())
        val renamed = requireBatch(notification(listOf(message("oi", 1000, person("Outro nome", "peer")))))
        assertEquals(first.identityHash, renamed.identityHash)
        assertEquals(first.events.single().eventKey, renamed.events.single().eventKey)
        assertEquals("Outro nome", renamed.displayLabel)
        assertNotEquals(first.identityHash, requireBatch(notification(), profile = 8).identityHash)
    }

    @Test fun `person key then uri are fallback identities but names never are`() {
        val byKey = requireBatch(notification(shortcut = null))
        assertEquals(OperationalIdentitySource.PERSON_KEY, byKey.identitySource)
        val byUri = requireBatch(notification(listOf(message("oi", 1000, person("Cliente", uri = "tel:+5511999999999"))), shortcut = null))
        assertEquals(OperationalIdentitySource.PERSON_URI, byUri.identitySource)
        assertNotEquals(byKey.identityHash, byUri.identityHash)
        assertNull(parse(notification(listOf(message("oi", 1000, person("Cliente"))), shortcut = null)))
    }

    @Test fun `same display name never merges peers and ambiguous batch is refused`() {
        val other = person("Cliente", "other")
        assertNotEquals(requireBatch(notification(shortcut = null)).identityHash,
            requireBatch(notification(listOf(message("oi", 1000, other)), shortcut = null)).identityHash)
        assertNull(parse(notification(listOf(message("oi", 1000), message("oi", 2000, other)))))
    }

    @Test fun `new contact without key or uri is accepted only through the chat shortcut`() {
        val anonymous = person("Joao Vitor")
        val batch = requireBatch(notification(listOf(message("Opa", 1000, anonymous)), shortcut = "90873639526453@lid"))
        assertEquals(OperationalIdentitySource.SHORTCUT, batch.identitySource)
        assertEquals("Joao Vitor", batch.displayLabel)
        assertEquals(listOf(false), batch.events.map { it.own })
        // Own messages keep being recognized through the self identity in the same chat.
        val mixed = requireBatch(notification(listOf(message("Opa", 1000, anonymous), message("resposta", 2000, self)),
            shortcut = "90873639526453@lid"))
        assertEquals(listOf(false, true), mixed.events.map { it.own })
        assertEquals(batch.identityHash, mixed.identityHash)
    }

    @Test fun `anonymous sender stays refused when the chat or our own messages cannot be told apart`() {
        val anonymous = person("Joao Vitor")
        assertNull(parse(notification(listOf(message("Opa", 1000, anonymous)), shortcut = null)))
        assertNull(parse(notification(listOf(message("Opa", 1000, anonymous), message("oi", 2000)), shortcut = "chat")))
        assertNull(parse(notification(listOf(message("Opa", 1000, anonymous), message("oi", 2000, person("Maria"))), shortcut = "chat")))
        assertNull(parse(notification(listOf(message("Opa", 1000, anonymous), message("Qual seu nome?", 2000, person("Você"))), shortcut = "chat")))
        assertNull(parse(notification(listOf(message("Opa", 1000, Person.Builder().build())), shortcut = "chat")))
        assertNull(parse(notification(listOf(message("Opa", 1000, person(" "))), shortcut = "chat")))
        val selfWithoutIdentityOrName = Notification.MessagingStyle(person(" ")).addMessage(message("Opa", 1000, anonymous))
        assertNull(parse(Notification.Builder(context, "test").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId("chat").setStyle(selfWithoutIdentityOrName).build()))
    }

    @Test fun `self without key or uri still accepts anonymous customer via shortcut`() {
        val selfNamedOnly = person("Você")
        val customer = person("+55 34 9999-0000")
        val batch = requireBatch(notification(
            messages = listOf(message("Opa", 1000, customer)),
            shortcut = "90873639526453@lid",
            user = selfNamedOnly,
        ))
        assertEquals(OperationalIdentitySource.SHORTCUT, batch.identitySource)
        assertEquals("+55 34 9999-0000", batch.displayLabel)
        assertEquals(listOf("Opa"), batch.events.map { it.body })
        assertEquals(listOf(false), batch.events.map { it.own })
    }

    @Test fun `self without key recognizes own reply matching self name alongside anonymous customer`() {
        val selfNamedOnly = person("Você")
        val customer = person("+55 34 9999-0000")
        val reply = person("Você")
        val batch = requireBatch(notification(
            messages = listOf(message("Opa", 1000, customer), message("Olá, tudo bem?", 2000, reply)),
            shortcut = "90873639526453@lid",
            user = selfNamedOnly,
        ))
        assertEquals(OperationalIdentitySource.SHORTCUT, batch.identitySource)
        assertEquals("+55 34 9999-0000", batch.displayLabel)
        assertEquals(listOf("Opa", "Olá, tudo bem?"), batch.events.map { it.body })
        assertEquals(listOf(false, true), batch.events.map { it.own })
    }

    @Test fun `self without key and without usable name refuses anonymous customer`() {
        val customer = person("+55 34 9999-0000")
        val blankSelf = notification(
            messages = listOf(message("Opa", 1000, customer)),
            shortcut = "90873639526453@lid",
            user = person(" "),
        )
        assertNull(parse(blankSelf))
        val namelessSelf = notification(
            messages = listOf(message("Opa", 1000, customer)),
            shortcut = "90873639526453@lid",
            user = person("Você"),
        ).apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Person.Builder().build())
            extras.remove(Notification.EXTRA_SELF_DISPLAY_NAME)
        }
        assertNull(parse(namelessSelf))
    }

    @Test fun `self without key recognizes own reply alongside saved contact with key`() {
        val selfNamedOnly = person("Você")
        val reply = person("Você")
        val batch = requireBatch(notification(
            messages = listOf(message("Oi", 1000, peer), message("Tudo certo", 2000, reply)),
            shortcut = "90873639526453@lid",
            user = selfNamedOnly,
        ))
        assertEquals(OperationalIdentitySource.SHORTCUT, batch.identitySource)
        assertEquals("Cliente", batch.displayLabel)
        assertEquals(listOf("Oi", "Tudo certo"), batch.events.map { it.body })
        assertEquals(listOf(false, true), batch.events.map { it.own })
        val withoutShortcut = requireBatch(notification(
            messages = listOf(message("Oi", 1000, peer), message("Tudo certo", 2000, reply)),
            shortcut = null,
            user = selfNamedOnly,
        ))
        assertEquals(OperationalIdentitySource.PERSON_KEY, withoutShortcut.identitySource)
        assertEquals(listOf(false, true), withoutShortcut.events.map { it.own })
    }

    @Test fun `anonymous sender named like self without key is treated as own with no customer message`() {
        val selfNamedOnly = person("Você")
        val sameNameSender = person("Você")
        val batch = requireBatch(notification(
            messages = listOf(message("Opa", 1000, sameNameSender)),
            shortcut = "90873639526453@lid",
            user = selfNamedOnly,
        ))
        assertEquals(OperationalIdentitySource.SHORTCUT, batch.identitySource)
        assertEquals("Conversa", batch.displayLabel)
        assertEquals(1, batch.events.size)
        assertTrue(batch.events.single().own)
        assertTrue(batch.events.none { !it.own })
        assertNull(parse(notification(
            messages = listOf(message("Opa", 1000, sameNameSender)),
            shortcut = null,
            user = selfNamedOnly,
        )))
    }

    @Test fun `self with key recognizes keyless reply named like self`() {
        val selfWithKey = person("Você", "self")
        val customer = person("Eu Msm", "peer")
        val reply = person("Você")
        val batch = requireBatch(notification(
            messages = listOf(message("Oi", 1000, customer), message("Tudo certo", 2000, reply)),
            shortcut = "90873639526453@lid",
            user = selfWithKey,
        ))
        assertEquals(OperationalIdentitySource.SHORTCUT, batch.identitySource)
        assertEquals("Eu Msm", batch.displayLabel)
        assertEquals(listOf("Oi", "Tudo certo"), batch.events.map { it.body })
        assertEquals(listOf(false, true), batch.events.map { it.own })
        val withoutShortcut = requireBatch(notification(
            messages = listOf(message("Oi", 1000, customer), message("Tudo certo", 2000, reply)),
            shortcut = null,
            user = selfWithKey,
        ))
        assertEquals(OperationalIdentitySource.PERSON_KEY, withoutShortcut.identitySource)
        assertEquals("Eu Msm", withoutShortcut.displayLabel)
        assertEquals(listOf(false, true), withoutShortcut.events.map { it.own })
        val ownOnly = requireBatch(notification(
            messages = listOf(message("Tudo certo", 2000, reply)),
            shortcut = "90873639526453@lid",
            user = selfWithKey,
        ))
        assertEquals(OperationalIdentitySource.SHORTCUT, ownOnly.identitySource)
        assertEquals("Conversa", ownOnly.displayLabel)
        assertEquals(listOf(true), ownOnly.events.map { it.own })
        assertNull(parse(notification(
            messages = listOf(message("Tudo certo", 2000, reply)),
            shortcut = null,
            user = selfWithKey,
        )))
    }

    @Test fun `self with key refuses anonymous sender without shortcut`() {
        val selfWithKey = person("Você", "self")
        val anonymous = person("Eu Msm")
        assertNull(parse(notification(
            messages = listOf(message("Oi", 1000, anonymous)),
            shortcut = null,
            user = selfWithKey,
        )))
    }

    @Test fun `unsafe envelope and malformed messages are rejected`() {
        assertNull(parse(notification(), pkg = "com.whatsapp"))
        assertNull(parse(notification(), profile = -1))
        assertNull(parse(notification(group = true)))
        assertNull(parse(notification().apply { flags = flags or Notification.FLAG_GROUP_SUMMARY }))
        assertNull(parse(Notification()))
        assertNull(parse(notification(listOf(message("oi", 0)))))
        assertNull(parse(notification(listOf(message(" ", 1000)))))
        assertNull(parse(notification(listOf(message("oi", 1000), message("bad", 2000, person("Unknown"))))))
    }

    @Test fun `oversized payload and batch are refused instead of truncated`() {
        assertNull(parse(notification(listOf(message("x".repeat(4097), 1000)))))
        // The Android builder may retain only 25. Exercise an oversized incoming extras payload directly.
        val oversized = notification((1..25).map { message("m$it", it.toLong()) })
        val payload = oversized.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!
        oversized.extras.putParcelableArray(Notification.EXTRA_MESSAGES, payload + payload.first())
        assertNull(parse(oversized))
        assertNull(parse(notification(shortcut = "x".repeat(1025))))
        assertNotNull(parse(notification((1..25).map { message("m$it", it.toLong()) })))
    }

    @Test fun `oversized own message is kept truncated as own speech and never drops the client message`() {
        val you = person("Você")
        val customer = person("+55 34 9999-0000")
        val own5000 = "R".repeat(5000)

        // Fala própria de 5000 sem chave + "1" do cliente: a fala do dono segue cortada (own) e o "1" segue do cliente.
        val keylessBatch = requireBatch(
            notification(
                messages = listOf(message(own5000, 1000, you), message("1", 2000, customer)),
                shortcut = "90873639526453@lid",
                user = you,
            ),
        )
        assertEquals("+55 34 9999-0000", keylessBatch.displayLabel)
        assertEquals(listOf(true, false), keylessBatch.events.map { it.own })
        assertEquals("1", keylessBatch.events.last().body)
        assertTrue(keylessBatch.events.first().body.length <= 4096)

        for (sender in listOf(self, null)) {
            val batch = requireBatch(notification(listOf(message(own5000, 1000, sender), message("1", 2000, peer))))
            assertEquals(listOf(true, false), batch.events.map { it.own })
            assertEquals("1", batch.events.last().body)
            assertTrue(batch.events.first().body.length <= 4096)
        }
    }

    @Test fun `oversized client message is skipped without dropping siblings and alone returns null without crashing`() {
        val client5000 = "C".repeat(5000)

        // Mensagem gigante do cliente sozinha não quebra e devolve null.
        assertNull(parse(notification(listOf(message(client5000, 1000, peer)))))

        // Mensagem gigante do cliente no meio do lote é descartada, mas as mensagens curtas do cliente ficam intactas.
        val mixed = requireBatch(
            notification(
                listOf(
                    message("oi", 1000, peer),
                    message(client5000, 2000, peer),
                    message("1", 3000, peer),
                ),
            ),
        )
        assertEquals(listOf("oi", "1"), mixed.events.map { it.body })
        assertEquals(listOf(false, false), mixed.events.map { it.own })

        // Segurança mantida: lote ambíguo com outro remetente continua recusado mesmo se a mensagem dele passar de 4096.
        val other = person("Outro", "other")
        assertNull(parse(notification(listOf(message(client5000, 1000, other), message("1", 2000, peer)))))
    }

    @Test fun `duplicate events collapse and own only batch requires shortcut`() {
        assertEquals(1, requireBatch(notification(listOf(message("oi", 1000), message("oi", 1000)))).events.size)
        assertTrue(requireBatch(notification(listOf(message("manual", 1000, null)))).events.single().own)
        assertNull(parse(notification(listOf(message("manual", 1000, null)), shortcut = null)))
    }

    private fun actionNotification(semantic: Int = Notification.Action.SEMANTIC_ACTION_REPLY,
        freeForm: Boolean = true, creator: String = "com.whatsapp.w4b"): Notification {
        val pending = PendingIntent.getBroadcast(context, semantic + creator.hashCode(),
            Intent("test.operational.$creator.$semantic"), PendingIntent.FLAG_UPDATE_CURRENT)
        shadowOf(pending).setCreatorPackage(creator)
        assertEquals(creator, pending.creatorPackage)
        val input = RemoteInput.Builder("reply").setAllowFreeFormInput(freeForm).setChoices(arrayOf("Sim")).build()
        val action = Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(semantic).addRemoteInput(input).build()
        return Notification.Builder(context, "test").addAction(action).build()
    }

    @Test fun `reply requires semantic reply and matching creator profile and package`() {
        val value = actionNotification()
        assertNotNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7, value) { 7 })
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7, value) { 8 })
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", -1, value) { -1 })
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp", 7, value) { 7 })
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7, actionNotification(creator = "other.app")) { 7 })
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7, actionNotification(semantic = 0)) { 7 })
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7, actionNotification(freeForm = false)) { 7 })
    }

    @Test fun `media attachments and whatsapp markers or deleted messages are flagged as non text`() {
        val withMime = Notification.MessagingStyle.Message("Olha esse corte", 1000, peer)
            .setData("image/jpeg", Uri.parse("content://com.whatsapp.w4b/media/1"))
        val emptyTextWithMime = Notification.MessagingStyle.Message("", 1001, peer)
            .setData("audio/ogg", Uri.parse("content://com.whatsapp.w4b/media/2"))
        val ownPhoto = Notification.MessagingStyle.Message("📷 Foto", 1002, self)
            .setData("image/jpeg", Uri.parse("content://com.whatsapp.w4b/media/3"))
        val mimeBatch = requireBatch(notification(listOf(withMime, emptyTextWithMime, ownPhoto)))
        assertEquals(3, mimeBatch.events.size)
        assertTrue(mimeBatch.events[0].media)
        assertFalse(mimeBatch.events[0].own)
        assertTrue(mimeBatch.events[1].media)
        assertTrue(mimeBatch.events[1].body.isNotBlank())
        assertTrue(mimeBatch.events[2].media)
        assertTrue(mimeBatch.events[2].own)
        // Anexo REAL (mime/uri na notificação) nunca é "só texto": mesmo com legenda que começa com marcador ("📷 Foto").
        assertTrue("anexo real não é só texto", mimeBatch.events.none { it.mediaFromBodyOnly })

        val nonTextMarkers = listOf(
            "📷 Foto",
            "  \uFE0F📷 Foto",
            "📷\uFE0F Foto",
            "🎥 Vídeo",
            "🎤 Mensagem de voz",
            "🎵 Áudio",
            "💟 Figurinha",
            "📄 comprovante.pdf",
            "📍 Localização",
            "👤 Carlos",
            "GIF",
            "🚫 Mensagem apagada",
            "Esta mensagem foi apagada",
            "Você apagou esta mensagem",
        )
        nonTextMarkers.forEachIndexed { idx, marker ->
            val parsed = requireBatch(notification(listOf(message(marker, 2000L + idx))))
            assertTrue("Esperava media=true para marcador '$marker'", parsed.events.single().media)
            assertTrue("Marcador '$marker' sem anexo real vem só do texto", parsed.events.single().mediaFromBodyOnly)
            assertFalse(parsed.events.single().own)
        }

        val plainTexts = listOf("Oi", "Foto", "1", "👍", "😀✂️")
        plainTexts.forEachIndexed { idx, text ->
            val parsed = requireBatch(notification(listOf(message(text, 3000L + idx))))
            assertFalse("Texto comum '$text' não deve ser marcado como mídia", parsed.events.single().media)
            assertFalse(parsed.events.single().mediaFromBodyOnly)
        }
    }

    @Test fun `client text starting with the forbidden sign is text while deleted markers and own messages stay non text`() {
        val typed = listOf("🚫 hoje não consigo ir", "🚫\uFE0F hoje não consigo ir", "🚫cancela o meu horário", "🚫 1",
            "🚫 a moça apagou meu horário, preciso remarcar", "🚫 meu horário foi apagado", "🚫 𝗛𝗼𝗷𝗲 𝗻𝗼𝗽𝗲")
        typed.forEachIndexed { idx, text ->
            val event = requireBatch(notification(listOf(message(text, 6200L + idx)))).events.single()
            assertFalse("'$text' é recado do cliente", event.media)
            assertFalse(event.mediaFromBodyOnly)
            assertEquals(text, event.body)
        }

        val deleted = listOf(
            "🚫", "🚫 ", "🚫 Mensagem apagada", "🚫 Esta mensagem foi apagada.", "🚫 Esta mensagem foi apagada pelo admin Bia",
            "🚫 Você apagou esta mensagem para todos", "🚫 Bia apagou esta mensagem", "🚫 This message was deleted by admin Bia",
            "🚫 Se eliminó este mensaje", "🚫 Eliminaste este mensaje", "🚫 Esta mensagem foi eliminada pelo admin Bia",
        )
        deleted.forEachIndexed { idx, text ->
            assertTrue("'$text' continua sendo mensagem apagada", requireBatch(notification(listOf(message(text, 6300L + idx)))).events.single().media)
        }

        val you = person("Você")
        val own = Notification.MessagingStyle.Message("🚫 hoje não abrimos", 6400L, you)
        val event = requireBatch(notification(listOf(own), user = you)).events.single()
        assertTrue(event.own)
        assertTrue("a mensagem da própria barbearia fica como estava", event.mediaFromBodyOnly)
    }

    @Test fun `a marker echoed as You with no attachment is media from body only, and a real attachment of the owner is not`() {
        val you = person("Você")
        val onlyText = Notification.MessagingStyle.Message("📍 Endereço: Rua das Flores, 123", 2000, you)
        val withFile = Notification.MessagingStyle.Message("📍 Endereço: Rua das Flores, 123", 2001, you)
            .setData("image/jpeg", Uri.parse("content://com.whatsapp.w4b/media/9"))
        val noCaptionFile = Notification.MessagingStyle.Message("", 2002, you)
            .setData("audio/ogg", Uri.parse("content://com.whatsapp.w4b/media/10"))
        val batch = requireBatch(notification(listOf(onlyText, withFile, noCaptionFile), user = you))
        assertEquals(listOf(true, true, true), batch.events.map { it.own })
        assertEquals(listOf(true, true, true), batch.events.map { it.media })
        assertEquals(listOf(true, false, false), batch.events.map { it.mediaFromBodyOnly })
    }

    @Test fun `media from body only requires media`() {
        assertTrue(OperationalEvent("k", "📍 oi", 1, own = true, media = true, mediaFromBodyOnly = true).mediaFromBodyOnly)
        assertFalse(OperationalEvent("k", "oi", 1, own = true).mediaFromBodyOnly)
        assertFalse("anexo real de mão: padrão é não ser só texto", OperationalEvent("k", "oi", 1, own = true, media = true).mediaFromBodyOnly)
        try {
            OperationalEvent("k", "oi", 1, own = true, media = false, mediaFromBodyOnly = true)
            fail("mediaFromBodyOnly sem media deve ser recusado")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test @Config(sdk = [26]) fun `android without semantic reply metadata fails closed`() {
        val pending = PendingIntent.getBroadcast(context, 1, Intent("old.android"), PendingIntent.FLAG_UPDATE_CURRENT)
        val action = Notification.Action.Builder(null, "Responder", pending)
            .addRemoteInput(RemoteInput.Builder("reply").build()).build()
        val value = Notification.Builder(context, "test").addAction(action).build()
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7, value) { 7 })
    }

    @Test fun `reactions in PT-BR EN and ES are flagged as non-text while normal text with reagiu stays text`() {
        val reactions = listOf(
            "Reagiu com 👍 a: \"Horário confirmado\"",
            "Reagiu com ❤️ a: \"Linha 1\nLinha 2\"",
            "Reacted 👍 to: \"Confirmed\"",
            "Reacted 😂 to \"See you there\"",
            "Reaccionó con 👍 a: \"Confirmado\"",
            "Reaccionó con ❤️ a \"Hola\"",
            "Reagiu com 👍 a uma foto",
            "Reagiu com ❤️ à sua foto",
            "Reagiu com 😂 ao vídeo",
            "Reagiu com ‼️ a uma foto",
            "Reagiu com 🤷🏻‍♂️ ao áudio",
            "Reagiu com 🙏🏽 a uma mensagem de voz",
            "Reacted 👍 to a photo",
            "Reaccionó con 👍 a una foto",
            "Reaccionó con 😂 al video",
            "Reagiu com 👍 à sua mensagem",
            "Reagiu com ❤️ à sua localização em tempo real",
            "Reacted 👍 to your message",
            "Reaccionó con 👍 a tu mensaje",
        )
        reactions.forEachIndexed { idx, body ->
            val event = requireBatch(notification(listOf(message(body, 4000L + idx)))).events.single()
            assertTrue("Reação '$body' deve ser tratada como mídia/não-texto", event.media)
            assertTrue("Reação '$body' sem anexo real vem só do texto", event.mediaFromBodyOnly)
            assertFalse(event.own)
        }

        val normalTexts = listOf(
            "Ele reagiu com 👍 a: \"oi\"",
            "Meu amigo reagiu bem ao corte",
            "Reagiu com calma a situação",
            "Reacted well to the haircut",
            "Reaccionó con calma a la noticia",
            "Reagiu com alergia ao produto",
            "Reagiu com ... a pomada, o que faço?",
            "reagiu com - a pele",
            "Reagiu com … ao creme",
            "Reagiu com 2 a 3 dias",
            "Reagiu com 👍",
            "👍 a uma foto",
            "Oi\nReagiu com 👍 a: \"oi\"",
        )
        normalTexts.forEachIndexed { idx, body ->
            val event = requireBatch(notification(listOf(message(body, 4100L + idx)))).events.single()
            assertFalse("Texto comum '$body' não pode ser tratado como reação/mídia", event.media)
            assertFalse(event.mediaFromBodyOnly)
        }
    }

    @Test fun `poll audio with headphone emoji and GIF with caption are flagged as non-text`() {
        val nonText = listOf(
            "\uD83D\uDCCA Qual dia preferem?",
            "\uD83D\uDCCA\uFE0F Enquete",
            "\uD83C\uDFA7 audio.mp3",
            "\uD83D\uDC7E GIF olha esse corte",
        )
        nonText.forEachIndexed { idx, body ->
            val event = requireBatch(notification(listOf(message(body, 4200L + idx)))).events.single()
            assertTrue("Marcador '$body' deve ser tratado como mídia/não-texto", event.media)
            assertTrue(event.mediaFromBodyOnly)
        }

        val normalTexts = listOf(
            "Quero marcar \uD83D\uDCCA",
            "Ouvi \uD83C\uDFA7 hoje",
        )
        normalTexts.forEachIndexed { idx, body ->
            val event = requireBatch(notification(listOf(message(body, 4250L + idx)))).events.single()
            assertFalse("Emoji no meio do texto '$body' continua sendo texto", event.media)
        }
    }

    @Test fun `deleted messages in Spanish and PT-PT without prohibition emoji are flagged as non-text`() {
        val deleted = listOf(
            "Se eliminó este mensaje",
            "Se eliminó este mensaje.",
            "Eliminaste este mensaje",
            "Mensaje eliminado",
            "Esta mensagem foi eliminada.",
            "Eliminaste esta mensagem",
            "Apagou esta mensagem",
        )
        deleted.forEachIndexed { idx, body ->
            val event = requireBatch(notification(listOf(message(body, 4300L + idx)))).events.single()
            assertTrue("Mensagem apagada '$body' deve ser tratada como mídia/não-texto", event.media)
            assertTrue(event.mediaFromBodyOnly)
        }

        val plain = requireBatch(notification(listOf(message("Acho que apagou esta mensagem ontem", 4350L)))).events.single()
        assertFalse("Frase contendo texto de apagada continua sendo texto", plain.media)
    }

    @Test fun `blank or invisible space client message is skipped without dropping siblings while blank own message still fails closed`() {
        val mixed = requireBatch(
            notification(
                listOf(
                    message("oi", 1000, peer),
                    message("\u3000", 2000, peer),
                    message("\u2000", 2500, peer),
                    message("", 2700, peer),
                    message("1", 3000, peer),
                ),
            ),
        )
        assertEquals(listOf("oi", "1"), mixed.events.map { it.body })
        assertEquals(listOf(false, false), mixed.events.map { it.own })

        // Sozinha, mensagem só de espaço invisível continua devolvendo null.
        assertNull(parse(notification(listOf(message("\u3000", 1000, peer)))))

        // Fala própria em branco sem mime/uri continua falhando fechado para nunca responder por cima do dono.
        assertNull(parse(notification(listOf(message("\u3000", 1000, self), message("oi", 2000, peer)))))

        // Lote ambíguo com outro remetente continua recusado mesmo se a mensagem dele for espaço invisível.
        val other = person("Outro", "other")
        assertNull(parse(notification(listOf(message("\u3000", 1000, other), message("oi", 2000, peer)))))
    }

    @Test fun `keycap reactions are flagged as non-text while plain digits stay text`() {
        val keycapReactions = listOf(
            "Reagiu com 1️⃣ a uma foto",
            "Reagiu com 0️⃣ à sua mensagem",
            "Reagiu com #️⃣ ao vídeo",
            "Reagiu com *️⃣ ao áudio",
            "Reagiu com 9\u20E3 a uma foto",
            "Reacted 1️⃣ to a photo",
            "Reaccionó con 2️⃣ a tu mensaje",
        )
        keycapReactions.forEachIndexed { idx, body ->
            val event = requireBatch(notification(listOf(message(body, 5000L + idx)))).events.single()
            assertTrue("Reação com keycap '$body' deve ser ignorada como mídia", event.media)
            assertTrue(event.mediaFromBodyOnly)
        }

        val plainTexts = listOf(
            "Reagiu com 1 a uma foto",
            "Reagiu com # a uma foto",
            "Reagiu com * a uma foto",
            "Reagiu com 2 a 3 dias",
        )
        plainTexts.forEachIndexed { idx, body ->
            val event = requireBatch(notification(listOf(message(body, 5100L + idx)))).events.single()
            assertFalse("Texto comum '$body' não pode virar reação", event.media)
            assertFalse(event.mediaFromBodyOnly)
        }
    }

    @Test fun `multiple contacts phone call prefixes and eliminou deletion verb are flagged as non-text`() {
        val nonText = listOf(
            "\uD83D\uDC65 3 contatos",
            "\uD83D\uDCDE Chamada de voz perdida",
            "\uD83D\uDEAB Bia eliminou esta mensagem",
        )
        nonText.forEachIndexed { idx, body ->
            val event = requireBatch(notification(listOf(message(body, 5200L + idx)))).events.single()
            assertTrue("Marcador '$body' deve ser tratado como mídia/não-texto", event.media)
            assertTrue(event.mediaFromBodyOnly)
        }
    }

    @Test fun `safeTake and parser displayLabel never split surrogate pairs at the boundary`() {
        assertEquals("", safeTake("😎", 0))
        assertEquals("", safeTake("😎", 1))
        assertEquals("😎", safeTake("😎", 2))
        assertEquals("a".repeat(39), safeTake("a".repeat(39) + "😎", 40))
        assertEquals("a".repeat(38) + "😎", safeTake("a".repeat(38) + "😎", 40))
        assertEquals("a".repeat(119), safeTake("a".repeat(119) + "😎", 120))
        assertEquals("a".repeat(159), safeTake("a".repeat(159) + "😎", 160))

        val longName = "a".repeat(159) + "😎"
        val parsed = requireBatch(notification(listOf(message("oi", 5300L, person(longName, "peer")))))
        assertEquals("a".repeat(159), parsed.displayLabel)
        assertFalse(parsed.displayLabel.last().isHighSurrogate())
    }

    @Test fun `isNonTextBody removes ZWSP ZWNJ bidi controls and isolates before matching media deletions and reactions`() {
        val nonText = listOf(
            "\u200B\u202E\uD83D\uDCF7 Foto\u202C",
            "\u200C\u2066GIF\u2069",
            "\u200B\u200CMensagem apagada\u202E",
            "Reagiu\u200B com \uD83D\uDC4D a: \"oi\"",
            "\u2066Reagiu com \uD83D\uDC4D a uma foto\u2069",
            "\u202A\uD83D\uDEAB\u202D\u200B Mensagem apagada\u202C",
        )
        nonText.forEachIndexed { idx, body ->
            val event = requireBatch(notification(listOf(message(body, 5400L + idx)))).events.single()
            assertTrue("Marcador com marcas invisíveis/bidi '$body' deve ser tratado como mídia/não-texto", event.media)
            assertTrue(event.mediaFromBodyOnly)
        }

        val plainTexts = listOf(
            "\uD83D\uDEAB\u200B hoje não consigo ir",
            "Família \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 hoje",
        )
        plainTexts.forEachIndexed { idx, body ->
            val event = requireBatch(notification(listOf(message(body, 5450L + idx)))).events.single()
            assertFalse("Texto comum '$body' não pode ser tratado como mídia", event.media)
            assertFalse(event.mediaFromBodyOnly)
        }

        assertNull(
            "Só marcas invisíveis sem anexo não pode gerar evento de texto",
            parse(notification(listOf(message("\u200B\u200C\u202A\u202E\u2066\u2069", 5490L)))),
        )
    }

    @Test fun `invisible bidi ZWSP and NBSP-only messages are ignored while visible text ZWJ emojis and raw body stay intact`() {
        val invisibleOnly = listOf(
            "\u200B",
            "\u200C",
            "\u200D",
            "\u200E\u200F",
            "\u202A\u202B\u202C\u202D\u202E",
            "\u2066\u2067\u2068\u2069",
            "\uFEFF",
            "\u00A0\u2007\u202F",
            "\u200B\u00A0\u202E\u2066 \t\n\u2069\u202F\uFEFF",
        )
        invisibleOnly.forEachIndexed { idx, body ->
            assertNull("Mensagem do cliente só com invisíveis '$body' deve ser ignorada", parse(notification(listOf(message(body, 7000L + idx, peer)))))
            assertNull("Fala própria só com invisíveis '$body' deve falhar fechado", parse(notification(listOf(message(body, 7050L + idx, self)))))
        }

        // No meio do lote, mensagens do cliente só com invisíveis são ignoradas sem descartar as válidas.
        val mixed = requireBatch(
            notification(
                listOf(
                    message("oi", 7100L, peer),
                    message("\u200B\u202E\u00A0\u202F", 7101L, peer),
                    message("\u2066\u200C\u2007\uFEFF\u2069", 7102L, peer),
                    message("1", 7103L, peer),
                ),
            ),
        )
        assertEquals(listOf("oi", "1"), mixed.events.map { it.body })
        assertEquals(listOf(false, false), mixed.events.map { it.own })

        // Fala própria só com invisíveis junto de fala válida do cliente falha fechado (não responde por cima do dono).
        assertNull(parse(notification(listOf(message("\u200B\u202E\u00A0", 7150L, self), message("oi", 7151L, peer)))))

        // Anexo real com legenda só de invisíveis cai no mime type.
        val mediaWithInvisibleCaption = Notification.MessagingStyle.Message("\u200B\u00A0\u202F", 7200L, peer)
            .setData("image/jpeg", Uri.parse("content://com.whatsapp.w4b/media/99"))
        val mediaEvent = requireBatch(notification(listOf(mediaWithInvisibleCaption))).events.single()
        assertEquals("image/jpeg", mediaEvent.body)
        assertTrue(mediaEvent.media)
        assertFalse(mediaEvent.mediaFromBodyOnly)

        // Quando há conteúdo visível, o rawBody original é preservado intacto (inclusive ZWJ e emojis).
        val visibleBodies = listOf(
            "\u200B Oi\u202F",
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67",
            "\u200B\uD83D\uDC69\u200D\uD83D\uDCBB\u200F",
        )
        visibleBodies.forEachIndexed { idx, body ->
            val event = requireBatch(notification(listOf(message(body, 7300L + idx, peer)))).events.single()
            assertEquals("rawBody original deve ser mantido", body, event.body)
            assertFalse(event.media)
        }
    }

    @Test fun `replyAction skips RemoteInput with null or blank resultKey without crashing`() {
        fun buildNotificationWithInputs(requestCode: Int, vararg inputs: RemoteInput): Notification {
            val pending = PendingIntent.getBroadcast(
                context,
                requestCode,
                Intent("test.operational.nullkey.$requestCode"),
                PendingIntent.FLAG_UPDATE_CURRENT,
            )
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val builder = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            inputs.forEach { builder.addRemoteInput(it) }
            return Notification.Builder(context, "test").addAction(builder.build()).build()
        }

        val nullKeyInput = RemoteInput.Builder("placeholder").setAllowFreeFormInput(true).build().also { input ->
            RemoteInput::class.java.getDeclaredField("mResultKey").apply { isAccessible = true }.set(input, null)
        }
        assertNull(nullKeyInput.resultKey)
        val blankKeyInput = RemoteInput.Builder("   ").setAllowFreeFormInput(true).build()
        val validInput = RemoteInput.Builder("reply").setAllowFreeFormInput(true).build()

        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7, buildNotificationWithInputs(101, nullKeyInput)) { 7 })
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7, buildNotificationWithInputs(102, blankKeyInput)) { 7 })
        val fallback = OperationalNotificationParser.replyAction(
            "com.whatsapp.w4b",
            7,
            buildNotificationWithInputs(103, nullKeyInput, blankKeyInput, validInput),
        ) { 7 }
        assertNotNull(fallback)
        assertEquals("reply", fallback!!.second.resultKey)
    }
}
