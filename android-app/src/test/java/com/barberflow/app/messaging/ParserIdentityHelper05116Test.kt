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
 * Regressões do lote 05116-parser-helper:
 * 1. Helpers unificados em [OperationalNotificationParser] (`MAX_IDENTITY`, `SelfProfile`, `validIdentityKey`,
 *    `validIdentityUri`, `normalizedVisibleName`, `selfProfile`, `isOwnPerson`) compartilhados com [NotificationParser].
 * 2. Seletores de variação suplementares VS17–VS256 (`U+E0100..U+E01EF`, ex.: `"\uDB40\uDD00"`) ignorados em
 *    `hasVisibleBody`, `isNonPersonalJid` e `stripNonTextProbeCodePoints`/`isNonTextBody` (preservando `U+20E3` e `rawBody`).
 * 3. Preservação das 3 divergências intencionais entre [NotificationParser] e [OperationalNotificationParser]:
 *    - `readPlatformUser` vs leitura inline de `EXTRA_MESSAGING_PERSON`;
 *    - `person == null` nas mensagens (ignorar/recusar última vs tratar como própria);
 *    - ramo anônimo `identity == null` (`self.displayName == null` e ausência de `shortcut`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ParserIdentityHelper05116Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val defaultSelf get() = person("Loja", key = "self")
    private val defaultPeer get() = person("Cliente", key = "peer")
    private val vs17 = "\uDB40\uDD00" // U+E0100
    private val vs256 = "\uDB40\uDDEF" // U+E01EF
    private val belowVs17 = "\uDB40\uDCFF" // U+E00FF
    private val aboveVs256 = "\uDB40\uDDF0" // U+E01F0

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
        shortcut: String? = "chat-05116",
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

    @Test(timeout = 30_000)
    fun `shared identity helpers validate keys uris normalized names selfProfile and isOwnPerson`() {
        assertEquals(1024, OperationalNotificationParser.MAX_IDENTITY)

        assertFalse(OperationalNotificationParser.SelfProfile(emptySet(), emptySet(), "Loja").hasIdentity)
        assertTrue(OperationalNotificationParser.SelfProfile(setOf("self"), emptySet(), null).hasIdentity)
        assertTrue(OperationalNotificationParser.SelfProfile(emptySet(), setOf("tel:+5511999990000"), null).hasIdentity)

        val exactMax = "k".repeat(OperationalNotificationParser.MAX_IDENTITY)
        val overMax = "k".repeat(OperationalNotificationParser.MAX_IDENTITY + 1)
        assertNull(OperationalNotificationParser.validIdentityKey(null))
        assertNull(OperationalNotificationParser.validIdentityKey(""))
        assertNull(OperationalNotificationParser.validIdentityKey("   "))
        assertEquals(exactMax, OperationalNotificationParser.validIdentityKey(exactMax))
        assertNull(OperationalNotificationParser.validIdentityKey(overMax))
        assertNull(OperationalNotificationParser.validIdentityKey("123@g.us"))
        assertNull(OperationalNotificationParser.validIdentityKey("123@g$vs17.us"))
        assertEquals("peer-1", OperationalNotificationParser.validIdentityKey("peer-1"))

        val exactMaxUri = "u".repeat(OperationalNotificationParser.MAX_IDENTITY)
        val overMaxUri = "u".repeat(OperationalNotificationParser.MAX_IDENTITY + 1)
        assertNull(OperationalNotificationParser.validIdentityUri(null))
        assertNull(OperationalNotificationParser.validIdentityUri(""))
        assertNull(OperationalNotificationParser.validIdentityUri("   "))
        assertNull(OperationalNotificationParser.validIdentityUri("name:Loja"))
        assertNull(OperationalNotificationParser.validIdentityUri("NAME:Loja"))
        assertEquals(exactMaxUri, OperationalNotificationParser.validIdentityUri(exactMaxUri))
        assertNull(OperationalNotificationParser.validIdentityUri(overMaxUri))
        assertNull(OperationalNotificationParser.validIdentityUri("wa:status@broadcast"))
        assertNull(OperationalNotificationParser.validIdentityUri("wa:status@broad${vs17}cast"))
        assertEquals("tel:+5534999990000", OperationalNotificationParser.validIdentityUri("tel:+5534999990000"))

        assertNull(OperationalNotificationParser.normalizedVisibleName(null))
        assertNull(OperationalNotificationParser.normalizedVisibleName(""))
        assertNull(OperationalNotificationParser.normalizedVisibleName("   "))
        assertNull(OperationalNotificationParser.normalizedVisibleName(vs17))
        assertNull(OperationalNotificationParser.normalizedVisibleName(vs256))
        assertEquals("Maria Silva", OperationalNotificationParser.normalizedVisibleName("\u200EMaria\u00A0\u00A0Silva\u200F"))
        assertEquals("João", OperationalNotificationParser.normalizedVisibleName("Jo\u0061\u0303o"))

        val compatStyle = NotificationCompat.MessagingStyle(
            compatPerson(name = "Nome Compat", key = "k-compat", uri = "tel:+5511000000001"),
        )
        val platformInvisible = compatPerson(name = vs17, key = "k-platform", uri = "tel:+5511000000002")
        val merged = OperationalNotificationParser.selfProfile(compatStyle, platformInvisible)
        assertEquals(setOf("k-platform", "k-compat"), merged.keys)
        assertEquals(setOf("tel:+5511000000002", "tel:+5511000000001"), merged.uris)
        assertEquals("Nome Compat", merged.displayName)
        assertTrue(merged.hasIdentity)

        val prioritized = OperationalNotificationParser.selfProfile(
            compatStyle,
            compatPerson(name = "\u200EPlataforma\u00A0Loja"),
        )
        assertEquals("Plataforma Loja", prioritized.displayName)

        val invalidSelf = OperationalNotificationParser.selfProfile(
            NotificationCompat.MessagingStyle(compatPerson(name = "Loja", key = "123@g.us", uri = "name:Loja")),
            null,
        )
        assertFalse(invalidSelf.hasIdentity)
        assertEquals("Loja", invalidSelf.displayName)

        val selfFull = OperationalNotificationParser.SelfProfile(
            keys = setOf("self-key"),
            uris = setOf("tel:+5534999990001"),
            displayName = "Loja",
        )
        assertTrue(OperationalNotificationParser.isOwnPerson(compatPerson(name = "Atendente", key = "self-key"), selfFull))
        assertTrue(
            OperationalNotificationParser.isOwnPerson(compatPerson(name = "Atendente", uri = "tel:+5534999990001"), selfFull),
        )
        assertFalse(OperationalNotificationParser.isOwnPerson(compatPerson(name = "Loja", key = "peer-key"), selfFull))
        assertFalse(
            OperationalNotificationParser.isOwnPerson(compatPerson(name = "Loja", uri = "tel:+5534999990002"), selfFull),
        )
        assertFalse(OperationalNotificationParser.isOwnPerson(compatPerson(name = "Loja", key = "   "), selfFull))
        assertFalse(OperationalNotificationParser.isOwnPerson(compatPerson(name = "Loja", key = overMax), selfFull))
        assertFalse(
            OperationalNotificationParser.isOwnPerson(
                compatPerson(name = "Loja", uri = "name:" + "a".repeat(OperationalNotificationParser.MAX_IDENTITY)),
                selfFull,
            ),
        )
        assertFalse(
            OperationalNotificationParser.isOwnPerson(
                compatPerson(name = "Loja", key = "self-key", uri = "123@g$vs17.us"),
                selfFull,
            ),
        )
        assertTrue(OperationalNotificationParser.isOwnPerson(compatPerson(name = "Loja", uri = "name:Loja"), selfFull))
        assertFalse(OperationalNotificationParser.isOwnPerson(compatPerson(name = "Cliente", uri = "name:Loja"), selfFull))

        val selfUriOnly = OperationalNotificationParser.SelfProfile(
            keys = emptySet(),
            uris = setOf("tel:+5534999990001"),
            displayName = "Maria",
        )
        assertFalse(OperationalNotificationParser.isOwnPerson(compatPerson(name = "Maria", key = "peer-maria"), selfUriOnly))

        val selfNoName = OperationalNotificationParser.SelfProfile(emptySet(), emptySet(), null)
        assertFalse(OperationalNotificationParser.isOwnPerson(compatPerson(name = null), selfNoName))
        assertTrue(OperationalNotificationParser.isOwnPerson(compatPerson(name = "\u200ELoj\u0061"), selfFull))
    }

    @Test(timeout = 30_000)
    fun `VS17 to VS256 are ignored in hasVisibleBody isNonPersonalJid and stripNonTextProbeCodePoints preserving keycap and rawBody`() {
        assertFalse(OperationalNotificationParser.hasVisibleBody(vs17))
        assertFalse(OperationalNotificationParser.hasVisibleBody(vs256))
        assertFalse(OperationalNotificationParser.hasVisibleBody("$vs17\u20E3"))
        assertFalse(OperationalNotificationParser.hasVisibleBody("\u200B$vs17\u00A0$vs256"))
        assertTrue(OperationalNotificationParser.hasVisibleBody(belowVs17))
        assertTrue(OperationalNotificationParser.hasVisibleBody(aboveVs256))

        val cjkWithVs17 = "\uD840\uDC00$vs17"
        assertTrue(OperationalNotificationParser.hasVisibleBody(cjkWithVs17))
        val cjkBatch = OperationalNotificationParser.parse(
            "com.whatsapp.w4b",
            7L,
            notification(listOf(message(cjkWithVs17, 1_000L))),
        )
        assertNotNull(cjkBatch)
        assertEquals(cjkWithVs17, cjkBatch!!.events.single().body)

        for ((idx, invisible) in listOf(vs17, vs256).withIndex()) {
            assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification(listOf(message(invisible, 2_000L + idx)))))
            assertNull(
                OperationalNotificationParser.parse(
                    "com.whatsapp.w4b",
                    7L,
                    notification(listOf(message(invisible, 2_100L + idx, defaultSelf))),
                ),
            )
            val labelBatch = OperationalNotificationParser.parse(
                "com.whatsapp.w4b",
                7L,
                notification(listOf(message("Oi", 2_200L + idx, person(invisible, key = "peer")))),
            )
            assertNotNull(labelBatch)
            assertEquals("Conversa", labelBatch!!.displayLabel)

            assertEquals(
                LegacyParseOutcome.Ignored,
                NotificationParser.parseOutcome("com.whatsapp.w4b", "k-vs-body-$idx", notification(listOf(message(invisible, 2_300L + idx))), 2_300L),
            )
            val invisibleSenderNotif = notification(listOf(message("teste salão em dia", 2_400L + idx, person(invisible, key = "peer"))))
            assertEquals(
                LegacyParseOutcome.Ignored,
                NotificationParser.parseOutcome("com.whatsapp.w4b", "k-vs-sender-$idx", invisibleSenderNotif, 2_400L),
            )
            val obs = NotificationParser.observation(invisibleSenderNotif, null)
            assertTrue("obs deve marcar remetente ausente: sim ($obs)", obs.contains("remetente ausente: sim"))
            assertTrue("obs deve marcar próprio: não ($obs)", obs.contains("próprio: não"))
        }

        val photoWithVs17 = "$vs17\uD83D\uDCF7 Foto"
        val photoEvent = OperationalNotificationParser.parse(
            "com.whatsapp.w4b",
            7L,
            notification(listOf(message(photoWithVs17, 3_000L))),
        )!!.events.single()
        assertTrue(photoEvent.media)
        assertTrue(photoEvent.mediaFromBodyOnly)
        assertEquals(photoWithVs17, photoEvent.body)

        val keycapReactionWithVs17 = "Reagiu com 1$vs17\u20E3 a uma foto"
        val keycapEvent = OperationalNotificationParser.parse(
            "com.whatsapp.w4b",
            7L,
            notification(listOf(message(keycapReactionWithVs17, 3_100L))),
        )!!.events.single()
        assertTrue("U+20E3 deve permanecer preservado após remover VS17", keycapEvent.media)
        assertTrue(keycapEvent.mediaFromBodyOnly)
        assertEquals(keycapReactionWithVs17, keycapEvent.body)

        val typedForbiddenWithVs256 = "$vs256\uD83D\uDEAB hoje não consigo ir"
        val typedEvent = OperationalNotificationParser.parse(
            "com.whatsapp.w4b",
            7L,
            notification(listOf(message(typedForbiddenWithVs256, 3_200L))),
        )!!.events.single()
        assertFalse(typedEvent.media)
        assertFalse(typedEvent.mediaFromBodyOnly)
        assertEquals(typedForbiddenWithVs256, typedEvent.body)

        val maskedJids = listOf(
            "123@g$vs17.us",
            "123@g$vs256.us",
            "status@broad${vs17}cast",
            "120363@news${vs256}letter",
        )
        for (jid in maskedJids) {
            assertTrue("Esperava isNonPersonalJid=true para '$jid'", OperationalNotificationParser.isNonPersonalJid(jid))
        }
        val groupShortcutNotif = notification(listOf(message("oi", 4_000L)), shortcut = "123@g$vs17.us")
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, groupShortcutNotif))
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-vs-jid", groupShortcutNotif, 4_000L),
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34])
    fun `readPlatformUser divergence stays intact between NotificationParser and OperationalNotificationParser`() {
        val wrongType = notification(listOf(message("teste salão em dia", 1_000L, defaultPeer))).apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Uri.parse("https://example.com/not-a-person"))
        }
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-wrong-platform", wrongType, 1_000L),
        )
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = true),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, wrongType),
        )

        val ownViaExtra = notification(
            messages = listOf(message("teste salão em dia", 2_000L, person("Atendente", key = "self"))),
            user = person("Loja"),
        ).apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, person("Loja", key = "self"))
        }
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-extra-own", ownViaExtra, 2_000L),
        )
        assertTrue(NotificationParser.observation(ownViaExtra, null).contains("próprio: sim"))
        val ownBatch = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, ownViaExtra)
        assertNotNull(ownBatch)
        assertTrue(ownBatch!!.events.single().own)

        val explicitNullExtra = notification(listOf(message("teste salão em dia", 3_000L, defaultPeer))).apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, null)
        }
        assertTrue(
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-null-extra", explicitNullExtra, 3_000L)
                is LegacyParseOutcome.Parsed,
        )
        assertTrue(
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, explicitNullExtra)
                is OperationalParseOutcome.Parsed,
        )
    }

    @Test(timeout = 30_000)
    fun `person null divergence stays intact between NotificationParser and OperationalNotificationParser`() {
        val earlierNull = notification(
            messages = listOf(
                message("eco sem remetente", 1_000L, null),
                message("teste salão em dia", 2_000L, defaultPeer),
            ),
        )
        val opEarlier = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, earlierNull)
        assertNotNull(opEarlier)
        assertEquals(listOf("eco sem remetente", "teste salão em dia"), opEarlier!!.events.map { it.body })
        assertEquals(listOf(true, false), opEarlier.events.map { it.own })

        val legacyEarlier = NotificationParser.parseOutcome("com.whatsapp.w4b", "k-null-earlier", earlierNull, 2_000L)
        assertTrue(legacyEarlier is LegacyParseOutcome.Parsed)
        assertEquals("teste salão em dia", (legacyEarlier as LegacyParseOutcome.Parsed).message.body)

        val latestNull = notification(
            messages = listOf(
                message("oi cliente", 1_000L, defaultPeer),
                message("eco final", 2_000L, null),
            ),
        )
        val opLatest = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, latestNull)
        assertNotNull(opLatest)
        assertEquals(listOf("oi cliente", "eco final"), opLatest!!.events.map { it.body })
        assertEquals(listOf(false, true), opLatest.events.map { it.own })

        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-null-latest", latestNull, 2_000L),
        )
    }

    @Test(timeout = 30_000)
    fun `anonymous identity null divergence stays intact for null displayName and absent shortcut`() {
        val noShortcutAnon = notification(
            messages = listOf(message("teste salão em dia", 1_000L, person("Cliente"))),
            shortcut = null,
            user = defaultSelf,
        )
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = true),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, noShortcutAnon),
        )
        val legacyNoShortcut = NotificationParser.parseOutcome("com.whatsapp.w4b", "k-anon-noshortcut", noShortcutAnon, 1_000L)
        assertTrue(legacyNoShortcut is LegacyParseOutcome.Parsed)
        assertEquals("Cliente", (legacyNoShortcut as LegacyParseOutcome.Parsed).message.sender)

        for ((idx, blankSelfName) in listOf("   ", vs17).withIndex()) {
            val nullDisplayNameSelf = notification(
                messages = listOf(message("teste salão em dia", 2_000L + idx, person("Cliente"))),
                shortcut = "90873639526453@lid",
                user = person(blankSelfName),
            )
            assertEquals(
                OperationalParseOutcome.Rejected(unsafeIndividualStyle = true),
                OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, nullDisplayNameSelf),
            )
            val legacyNullSelf = NotificationParser.parseOutcome(
                "com.whatsapp.w4b",
                "k-anon-nullself-$idx",
                nullDisplayNameSelf,
                2_000L + idx,
            )
            assertTrue("NotificationParser preserva ramo self.displayName == null (índice $idx)", legacyNullSelf is LegacyParseOutcome.Parsed)
            assertEquals("Cliente", (legacyNullSelf as LegacyParseOutcome.Parsed).message.sender)
        }

        val homonymousInvalidKey = notification(
            messages = listOf(message("teste salão em dia", 3_000L, person("Maria", key = " "))),
            shortcut = "90873639526453@lid",
            user = person("Maria", key = "self-maria"),
        )
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = true),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, homonymousInvalidKey),
        )
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-anon-homonymous", homonymousInvalidKey, 3_000L),
        )
    }
}
