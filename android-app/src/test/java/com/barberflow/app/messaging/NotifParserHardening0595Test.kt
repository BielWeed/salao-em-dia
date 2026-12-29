package com.barberflow.app.messaging

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BadParcelableException
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import android.os.Process
import android.os.UserHandle
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.os.BundleCompat
import com.barberflow.app.data.AppDatabase
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPendingIntent

/** Parcelable cujo CREATOR lança BadParcelableException ao ler um Bundle empacotado. */
class ThrowingParcelable : Parcelable {
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(1)
    }

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<ThrowingParcelable> = object : Parcelable.Creator<ThrowingParcelable> {
            override fun createFromParcel(source: Parcel): ThrowingParcelable =
                throw BadParcelableException("parcel corrompido")

            override fun newArray(size: Int): Array<ThrowingParcelable?> = arrayOfNulls(size)
        }
    }
}

/** Parcelable que conta quantas vezes createFromParcel foi acionado antes de lançar BadParcelableException. */
class CountingBadParcelable : Parcelable {
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(1)
    }

    companion object {
        val calls = AtomicInteger(0)

        @JvmField
        val CREATOR: Parcelable.Creator<CountingBadParcelable> = object : Parcelable.Creator<CountingBadParcelable> {
            override fun createFromParcel(source: Parcel): CountingBadParcelable {
                calls.incrementAndGet()
                throw BadParcelableException("parcel contado corrompido")
            }

            override fun newArray(size: Int): Array<CountingBadParcelable?> = arrayOfNulls(size)
        }
    }
}

/** Shadow de PendingIntent para simular exceções de IPC em creatorPackage e creatorUserHandle. */
@Implements(PendingIntent::class)
class NotifHardeningPendingIntentShadow : ShadowPendingIntent() {
    var creatorUser: UserHandle? = Process.myUserHandle()
    var creatorPackageError: RuntimeException? = null
    var creatorUserHandleError: RuntimeException? = null

    @Implementation
    public override fun getCreatorPackage(): String? {
        creatorPackageError?.let { throw it }
        return super.getCreatorPackage()
    }

    @Implementation
    fun getCreatorUserHandle(): UserHandle? {
        creatorUserHandleError?.let { throw it }
        return creatorUser
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [NotifHardeningPendingIntentShadow::class])
class NotifParserHardening0595Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val preferences get() = context.getSharedPreferences("messaging_safety", 0)
    private val originalListenerBackground = WhatsAppNotificationService.background
    private val self get() = Person.Builder().setName("Loja").setKey("self").build()
    private val peer get() = Person.Builder().setName("Cliente").setKey("peer").build()

    @Before
    fun setUp() {
        CountingBadParcelable.calls.set(0)
        WhatsAppNotificationService.background = { it.run() }
        preferences.edit().clear().commit()
    }

    @After
    fun tearDown() {
        WhatsAppNotificationService.background = originalListenerBackground
        MessagingSettings(context).setListenerConnected(false)
        preferences.edit().clear().commit()
        AppDatabase.resetForTest()
    }

    private fun operationalNotification(
        body: String = "oi",
        at: Long = 1_000L,
        shortcut: String? = "chat",
        sender: Person = peer,
        user: Person = self,
    ): Notification {
        val style = Notification.MessagingStyle(user)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, at, sender))
        return Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun legacyNotification(
        userDisplayName: String = "Loja",
        sender: String? = "Cliente",
        body: String = "oi",
        at: Long = 1_000L,
    ): Notification = Notification.Builder(context, "test")
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setStyle(Notification.MessagingStyle(userDisplayName).addMessage(body, at, sender))
        .build()

    private fun pendingIntent(
        requestCode: Int,
        creatorPackage: String = "com.whatsapp.w4b",
        creatorUser: UserHandle? = Process.myUserHandle(),
        creatorPackageError: RuntimeException? = null,
        creatorUserHandleError: RuntimeException? = null,
    ): PendingIntent {
        val pending = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent("local.test.notif0595.$requestCode"),
            PendingIntent.FLAG_UPDATE_CURRENT,
        )
        shadowOf(pending).setCreatorPackage(creatorPackage)
        Shadow.extract<NotifHardeningPendingIntentShadow>(pending).apply {
            this.creatorUser = creatorUser
            this.creatorPackageError = creatorPackageError
            this.creatorUserHandleError = creatorUserHandleError
        }
        return pending
    }

    private fun validReplyAction(requestCode: Int, resultKey: String = "reply"): Notification.Action {
        val pending = pendingIntent(requestCode)
        val input = RemoteInput.Builder(resultKey).setAllowFreeFormInput(true).build()
        return Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(input)
            .build()
    }

    private fun roundTripBundle(source: Bundle): Bundle {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(source)
            parcel.setDataPosition(0)
            checkNotNull(parcel.readBundle(ThrowingParcelable::class.java.classLoader))
        } finally {
            parcel.recycle()
        }
    }

    private fun extrasWithCorruptedMessages(): Bundle = roundTripBundle(
        Bundle().apply {
            putParcelable(Notification.EXTRA_MESSAGES, ThrowingParcelable())
        },
    )

    private fun notificationWithCorruptedMessageBundle(parcelable: Parcelable = ThrowingParcelable()): Notification {
        val notif = operationalNotification()
        @Suppress("DEPRECATION")
        val rawMsg = notif.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!![0] as Bundle
        val corruptedMsg = roundTripBundle(
            Bundle(rawMsg).apply { putParcelable("extra_corrompido", parcelable) },
        )
        notif.extras.putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf<Parcelable>(corruptedMsg))
        return notif
    }

    private fun awaitObservation(predicate: (String) -> Boolean): String {
        val deadline = System.currentTimeMillis() + 5_000L
        while (true) {
            val current = preferences.getString("notification_observation", null)
            if (current != null && predicate(current)) return current
            check(System.currentTimeMillis() < deadline) {
                "observação esperada não foi gravada em fundo (atual: $current)"
            }
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun `operational parse fails closed on wrong type in EXTRA_MESSAGING_PERSON on API 28 including own-only`() {
        val wrongParcelable = operationalNotification().apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Uri.parse("https://example.com/not-a-person"))
        }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, wrongParcelable))

        val wrongString = operationalNotification().apply {
            extras.putString(Notification.EXTRA_MESSAGING_PERSON, "nao-e-person")
        }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, wrongString))

        // Regressão BLOQUEIA #1: em own-only, cair em style.user perderia a key de self e inverteria own para false.
        val ownAlias = Person.Builder().setName("Loja Outro Nome").setKey("self").build()
        val ownOnlyControl = operationalNotification(body = "eco meu", sender = ownAlias, user = self)
        val controlBatch = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, ownOnlyControl)
        assertNotNull(controlBatch)
        assertTrue(controlBatch!!.events.single().own)

        val ownOnlyWrongPerson = operationalNotification(body = "eco meu", sender = ownAlias, user = self).apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Uri.parse("https://example.com/not-a-person"))
        }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, ownOnlyWrongPerson))

        // Chave presente com valor nulo explícito continua caindo em style.user.
        val explicitNull = operationalNotification().apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, null)
        }
        val nullBatch = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, explicitNull)
        assertNotNull(nullBatch)
        assertEquals(listOf("oi"), nullBatch!!.events.map { it.body })
        assertEquals(listOf(false), nullBatch.events.map { it.own })
    }

    @Test
    @Config(sdk = [34])
    fun `operational parse fails closed on wrong type in EXTRA_MESSAGING_PERSON on API 34 including own-only`() {
        val wrongParcelable = operationalNotification().apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Uri.parse("https://example.com/not-a-person"))
        }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, wrongParcelable))

        // Bundle empacotado (LazyValue na API 34): não pode silenciar BadTypeParcelableException como ausência.
        val parceledWrongPerson = operationalNotification().apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Uri.parse("https://example.com/not-a-person"))
            extras = roundTripBundle(extras)
        }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, parceledWrongPerson))

        val wrongString = operationalNotification().apply {
            extras.putString(Notification.EXTRA_MESSAGING_PERSON, "nao-e-person")
        }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, wrongString))

        val ownAlias = Person.Builder().setName("Loja Outro Nome").setKey("self").build()
        val ownOnlyWrongPerson = operationalNotification(body = "eco meu", sender = ownAlias, user = self).apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Uri.parse("https://example.com/not-a-person"))
        }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, ownOnlyWrongPerson))

        val explicitNull = operationalNotification().apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, null)
        }
        val nullBatch = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, explicitNull)
        assertNotNull(nullBatch)
        assertEquals(listOf("oi"), nullBatch!!.events.map { it.body })
        assertEquals(listOf(false), nullBatch.events.map { it.own })
    }

    @Test
    fun `operational parse fails closed on wrong type in message bundle uri without type on API 28 and keeps valid uri as media`() {
        val withWrongUri = operationalNotification(body = "1")
        @Suppress("DEPRECATION")
        val wrongMsg = withWrongUri.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!![0] as Bundle
        wrongMsg.remove("type")
        wrongMsg.putParcelable("uri", Intent("local.test.wrong.uri"))
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, withWrongUri))

        val withNullUri = operationalNotification(body = "1")
        @Suppress("DEPRECATION")
        val nullUriMsg = withNullUri.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!![0] as Bundle
        nullUriMsg.remove("type")
        nullUriMsg.putParcelable("uri", null)
        val plainBatch = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, withNullUri)
        assertNotNull(plainBatch)
        assertEquals("1", plainBatch!!.events.single().body)
        assertFalse(plainBatch.events.single().media)
        assertFalse(plainBatch.events.single().mediaFromBodyOnly)

        val withValidUri = operationalNotification()
        @Suppress("DEPRECATION")
        val validMsg = withValidUri.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!![0] as Bundle
        validMsg.remove("type")
        validMsg.putParcelable("uri", Uri.parse("content://com.whatsapp.w4b/media/1"))
        val mediaBatch = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, withValidUri)
        assertNotNull(mediaBatch)
        assertTrue(mediaBatch!!.events.single().media)
        assertFalse(mediaBatch.events.single().mediaFromBodyOnly)
    }

    @Test
    @Config(sdk = [34])
    fun `operational parse fails closed on wrong type in message bundle uri without type on API 34 and keeps Parcelable array alignment`() {
        val withWrongUri = operationalNotification(body = "1")
        val wrongMsg = checkNotNull(
            BundleCompat.getParcelableArray(withWrongUri.extras, Notification.EXTRA_MESSAGES, Parcelable::class.java),
        )[0] as Bundle
        wrongMsg.remove("type")
        wrongMsg.putParcelable("uri", Intent("local.test.wrong.uri"))
        withWrongUri.extras.putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf<Parcelable>(wrongMsg))
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, withWrongUri))

        // Bundle empacotado (LazyValue na API 34): tipo errado em "uri" não pode virar texto "1".
        val withParceledWrongUri = operationalNotification(body = "1")
        val rawWrongMsg = checkNotNull(
            BundleCompat.getParcelableArray(withParceledWrongUri.extras, Notification.EXTRA_MESSAGES, Parcelable::class.java),
        )[0] as Bundle
        rawWrongMsg.remove("type")
        rawWrongMsg.putParcelable("uri", Intent("local.test.wrong.uri"))
        withParceledWrongUri.extras.putParcelableArray(
            Notification.EXTRA_MESSAGES,
            arrayOf<Parcelable>(roundTripBundle(rawWrongMsg)),
        )
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, withParceledWrongUri))

        val withNullUri = operationalNotification(body = "1")
        val nullUriMsg = checkNotNull(
            BundleCompat.getParcelableArray(withNullUri.extras, Notification.EXTRA_MESSAGES, Parcelable::class.java),
        )[0] as Bundle
        nullUriMsg.remove("type")
        nullUriMsg.putParcelable("uri", null)
        withNullUri.extras.putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf<Parcelable>(nullUriMsg))
        val plainBatch = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, withNullUri)
        assertNotNull(plainBatch)
        assertEquals("1", plainBatch!!.events.single().body)
        assertFalse(plainBatch.events.single().media)

        val withValidUri = operationalNotification()
        val validMsg = checkNotNull(
            BundleCompat.getParcelableArray(withValidUri.extras, Notification.EXTRA_MESSAGES, Parcelable::class.java),
        )[0] as Bundle
        validMsg.remove("type")
        validMsg.putParcelable("uri", Uri.parse("content://com.whatsapp.w4b/media/42"))
        // Parcelable[] puro (não Bundle[]) confirma que não passamos Bundle::class.java no BundleCompat.
        withValidUri.extras.putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf<Parcelable>(validMsg))
        val mediaBatch = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, withValidUri)
        assertNotNull(mediaBatch)
        assertTrue(mediaBatch!!.events.single().media)
        assertFalse(mediaBatch.events.single().mediaFromBodyOnly)
    }

    @Test
    @Config(sdk = [34])
    fun `operational parse enforces MAX_EVENTS on Parcelable array on API 34`() {
        val notif = operationalNotification()
        val templateMsg = checkNotNull(
            BundleCompat.getParcelableArray(notif.extras, Notification.EXTRA_MESSAGES, Parcelable::class.java),
        )[0] as Bundle
        val oversized = Array<Parcelable>(26) { index ->
            Bundle(templateMsg).apply { putLong("time", 1_000L + index) }
        }
        notif.extras.putParcelableArray(Notification.EXTRA_MESSAGES, oversized)
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notif))
    }

    @Test
    fun `extras null returns null in both parsers and safe refusal in observation`() {
        val empty = Notification().apply { extras = null }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, empty))
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", empty, 1_000L))
        assertTrue(NotificationParser.observation(empty, null).contains("Leitura segura: recusada"))

        val stripped = operationalNotification().apply { extras = null }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, stripped))
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", stripped, 1_000L))
        assertTrue(NotificationParser.observation(stripped, null).contains("Leitura segura: recusada"))
    }

    @Test
    fun `operational parse returns null when EXTRA_MESSAGES is non-array or throws BadParcelableException`() {
        val nonArray = operationalNotification().apply {
            extras.putString(Notification.EXTRA_MESSAGES, "nao-e-array")
        }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, nonArray))

        // Bundle novo por asserção: BaseBundle.initializeFromParcelLocked não tem try/finally após BadParcelableException.
        assertTrue(
            runCatching {
                BundleCompat.getParcelableArray(extrasWithCorruptedMessages(), Notification.EXTRA_MESSAGES, Parcelable::class.java)
            }.exceptionOrNull() is BadParcelableException,
        )
        val badParcelNotification = Notification().apply { extras = extrasWithCorruptedMessages() }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, badParcelNotification))
    }

    @Test
    fun `both parsers return null and observation omits content when MessagingStyle throws NullPointerException`() {
        val broken = operationalNotification().apply {
            extras.putString("android.messagingStyleUser", "nao-e-bundle")
        }
        assertTrue(
            runCatching {
                NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(broken)
            }.exceptionOrNull() is NullPointerException,
        )
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, broken))
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", broken, 1_000L))
        assertEquals(
            "Metadados de notificação incompatíveis; conteúdo omitido.",
            NotificationParser.observation(broken, null),
        )
    }

    @Test
    fun `both parsers return null when message bundle unparceling throws BadParcelableException`() {
        // Bundle novo por asserção: BaseBundle.initializeFromParcelLocked deixa mParcelledData no meio do parcel.
        assertTrue(
            runCatching {
                NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notificationWithCorruptedMessageBundle())
            }.exceptionOrNull() is BadParcelableException,
        )
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notificationWithCorruptedMessageBundle()))
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", notificationWithCorruptedMessageBundle(), 1_000L))
        assertEquals(
            "Metadados de notificação incompatíveis; conteúdo omitido.",
            NotificationParser.observation(notificationWithCorruptedMessageBundle(), null),
        )
    }

    @Test
    fun `both parsers handle malformed MessagingStyle fields without crashing`() {
        // Remover selfDisplayName e messagingStyleUser para que constructCompatStyleForBundle chegue a ler android.template.
        val badTemplate = operationalNotification().apply {
            extras.remove("android.selfDisplayName")
            extras.remove("android.messagingStyleUser")
            extras.putInt("android.template", 42)
        }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, badTemplate))
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", badTemplate, 1_000L))

        val badMessagesString = operationalNotification().apply {
            extras.putString("android.messages", "nao-e-array")
        }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, badMessagesString))
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", badMessagesString, 1_000L))

        val nonBundleElement = operationalNotification().apply {
            extras.putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf<Parcelable>(Uri.parse("https://example.com/item")))
        }
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, nonBundleElement))
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", nonBundleElement, 1_000L))

        val badPersonInMessage = operationalNotification()
        @Suppress("DEPRECATION")
        val msg = badPersonInMessage.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!![0] as Bundle
        msg.putString("person", "nao-e-bundle")
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, badPersonInMessage))
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", badPersonInMessage, 1_000L))
    }

    @Test
    fun `BadParcelableException from notification shortcutId still propagates from both parsers`() {
        val base = operationalNotification()
        val broken = object : Notification() {
            init {
                extras = base.extras
            }

            override fun getShortcutId(): String = throw BadParcelableException("shortcut corrompido")
        }
        assertTrue(
            runCatching { OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, broken) }
                .exceptionOrNull() is BadParcelableException,
        )
        assertTrue(
            runCatching { NotificationParser.parse("com.whatsapp.w4b", "chat", broken, 1_000L) }
                .exceptionOrNull() is BadParcelableException,
        )
    }

    @Test
    fun `replyAction skips null entries in actions for both parsers`() {
        val onlyNull = Notification().apply {
            @Suppress("UNCHECKED_CAST")
            actions = arrayOf<Notification.Action?>(null) as Array<Notification.Action>
        }
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7L, onlyNull) { 7L })
        assertNull(NotificationParser.replyAction(onlyNull))

        val valid = validReplyAction(101, "reply-after-null")
        val mixed = Notification().apply {
            @Suppress("UNCHECKED_CAST")
            actions = arrayOf<Notification.Action?>(null, valid) as Array<Notification.Action>
        }
        val opResult = OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7L, mixed) { 7L }
        assertNotNull(opResult)
        assertEquals("reply-after-null", opResult!!.second.resultKey)

        val legacyResult = NotificationParser.replyAction(mixed)
        assertNotNull(legacyResult)
        assertEquals("reply-after-null", legacyResult!!.second.resultKey)
    }

    @Test
    fun `replyAction skips null entries in remoteInputs for both parsers`() {
        val pending = pendingIntent(102)
        val validInput = RemoteInput.Builder("reply-valid").setAllowFreeFormInput(true).build()
        @Suppress("DEPRECATION")
        val onlyNullInputs = object : Notification.Action(0, "Responder", pending) {
            override fun getSemanticAction(): Int = Notification.Action.SEMANTIC_ACTION_REPLY

            @Suppress("UNCHECKED_CAST")
            override fun getRemoteInputs(): Array<RemoteInput> =
                arrayOf<RemoteInput?>(null) as Array<RemoteInput>
        }
        val onlyNullNotification = Notification().apply { actions = arrayOf(onlyNullInputs) }
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7L, onlyNullNotification) { 7L })
        assertNull(NotificationParser.replyAction(onlyNullNotification))

        @Suppress("DEPRECATION")
        val mixedInputs = object : Notification.Action(0, "Responder", pending) {
            override fun getSemanticAction(): Int = Notification.Action.SEMANTIC_ACTION_REPLY

            @Suppress("UNCHECKED_CAST")
            override fun getRemoteInputs(): Array<RemoteInput> =
                arrayOf<RemoteInput?>(null, validInput) as Array<RemoteInput>
        }
        val mixedNotification = Notification().apply { actions = arrayOf(mixedInputs) }
        val opResult = OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7L, mixedNotification) { 7L }
        assertNotNull(opResult)
        assertEquals("reply-valid", opResult!!.second.resultKey)

        val legacyResult = NotificationParser.replyAction(mixedNotification)
        assertNotNull(legacyResult)
        assertEquals("reply-valid", legacyResult!!.second.resultKey)
    }

    @Test
    fun `replyAction skips action when creatorPackage throws RuntimeException for both parsers`() {
        val badPending = pendingIntent(103, creatorPackageError = SecurityException("ipc-falhou"))
        val badAction = Notification.Action.Builder(null, "Quebrada", badPending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("reply-bad").setAllowFreeFormInput(true).build())
            .build()
        val onlyBad = Notification().apply { actions = arrayOf(badAction) }
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7L, onlyBad) { 7L })
        assertNull(NotificationParser.replyAction(onlyBad))

        val goodAction = validReplyAction(104, "reply-ok")
        val fallback = Notification().apply { actions = arrayOf(badAction, goodAction) }
        val opResult = OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7L, fallback) { 7L }
        assertNotNull(opResult)
        assertEquals("reply-ok", opResult!!.second.resultKey)

        val legacyResult = NotificationParser.replyAction(fallback)
        assertNotNull(legacyResult)
        assertEquals("reply-ok", legacyResult!!.second.resultKey)
    }

    @Test
    fun `replyAction skips action when creatorUserHandle throws RuntimeException for both parsers`() {
        val badPending = pendingIntent(105, creatorUserHandleError = IllegalStateException("user-ipc-falhou"))
        val badAction = Notification.Action.Builder(null, "Quebrada", badPending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("reply-bad").setAllowFreeFormInput(true).build())
            .build()
        val onlyBad = Notification().apply { actions = arrayOf(badAction) }
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7L, onlyBad) { 7L })
        assertNull(NotificationParser.replyAction(onlyBad))

        val goodAction = validReplyAction(106, "reply-ok")
        val fallback = Notification().apply { actions = arrayOf(badAction, goodAction) }
        val opResult = OperationalNotificationParser.replyAction("com.whatsapp.w4b", 7L, fallback) { 7L }
        assertNotNull(opResult)
        assertEquals("reply-ok", opResult!!.second.resultKey)

        val legacyResult = NotificationParser.replyAction(fallback)
        assertNotNull(legacyResult)
        assertEquals("reply-ok", legacyResult!!.second.resultKey)
    }

    @Test
    fun `NotificationParser parse and observation trim userDisplayName with surrounding spaces`() {
        val ownTrimmed = legacyNotification(userDisplayName = " Loja ", sender = "Loja", body = "teste salão em dia")
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", ownTrimmed, 1_000L))
        assertTrue(NotificationParser.observation(ownTrimmed, null).contains("próprio: sim"))

        val ownBothSpaced = legacyNotification(userDisplayName = " Loja ", sender = " Loja ", body = "teste salão em dia")
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", ownBothSpaced, 1_000L))
        assertTrue(NotificationParser.observation(ownBothSpaced, null).contains("próprio: sim"))

        val customer = legacyNotification(userDisplayName = " Loja ", sender = " Cliente ", body = "oi")
        val parsedCustomer = NotificationParser.parse("com.whatsapp.w4b", "chat", customer, 1_000L)
        assertNotNull(parsedCustomer)
        assertEquals("Cliente", parsedCustomer!!.sender)
        assertTrue(NotificationParser.observation(customer, parsedCustomer).contains("próprio: não"))

        val blankSelf = legacyNotification(userDisplayName = "   ", sender = "Cliente", body = "oi")
        val parsedBlankSelf = NotificationParser.parse("com.whatsapp.w4b", "chat", blankSelf, 1_000L)
        assertNotNull(parsedBlankSelf)
        assertTrue(NotificationParser.observation(blankSelf, parsedBlankSelf).contains("próprio: não"))
    }

    @Test
    fun `AndroidMessagingAdapter send handles RuntimeException and rethrows CancellationException from notificationFor`() = runBlocking {
        val runtimeAdapter = AndroidMessagingAdapter(context) { throw SecurityException("indisponível") }
        assertEquals(SendResult.Unavailable("Notificação indisponível"), runtimeAdapter.send("chat", "oi"))

        val cancelledAdapter = AndroidMessagingAdapter(context) { throw CancellationException("cancelado") }
        val caught = runCatching { cancelledAdapter.send("chat", "oi") }.exceptionOrNull()
        assertTrue(caught is CancellationException)
    }

    @Test
    fun `AndroidMessagingAdapter send handles RuntimeException and rethrows CancellationException from replyAction`() = runBlocking {
        val pending = pendingIntent(107)
        @Suppress("DEPRECATION")
        val throwingSemantic = object : Notification.Action(0, "Responder", pending) {
            override fun getSemanticAction(): Int = throw IllegalStateException("ação corrompida")
        }
        val semanticAdapter = AndroidMessagingAdapter(context) { Notification().apply { actions = arrayOf(throwingSemantic) } }
        assertEquals(SendResult.Unavailable("Sem ação de resposta"), semanticAdapter.send("chat", "oi"))

        @Suppress("DEPRECATION")
        val throwingInputs = object : Notification.Action(0, "Responder", pending) {
            override fun getSemanticAction(): Int = Notification.Action.SEMANTIC_ACTION_REPLY
            override fun getRemoteInputs(): Array<RemoteInput> = throw IllegalStateException("inputs corrompidos")
        }
        val inputsAdapter = AndroidMessagingAdapter(context) { Notification().apply { actions = arrayOf(throwingInputs) } }
        assertEquals(SendResult.Unavailable("Sem ação de resposta"), inputsAdapter.send("chat", "oi"))

        @Suppress("DEPRECATION")
        val cancelledAction = object : Notification.Action(0, "Responder", pending) {
            override fun getSemanticAction(): Int = throw CancellationException("cancelado")
        }
        val cancelledAdapter = AndroidMessagingAdapter(context) { Notification().apply { actions = arrayOf(cancelledAction) } }
        val caught = runCatching { cancelledAdapter.send("chat", "oi") }.exceptionOrNull()
        assertTrue(caught is CancellationException)

        val validNotification = Notification().apply { actions = arrayOf(validReplyAction(108)) }
        val validAdapter = AndroidMessagingAdapter(context) { validNotification }
        assertEquals(SendResult.Sent, validAdapter.send("chat", "oi"))
    }

    @Test(timeout = 30_000)
    fun `operational onNotificationPosted with corrupted MessagingStyle never increments op_failures or pauses robot`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.operationalAttemptHandler = { null }
            val previousDiagnostic = "Resposta encaminhada à ação Android; entrega não confirmada."
            settings.diagnostic(previousDiagnostic)

            val npeNotif = operationalNotification().apply {
                extras.putString("android.messagingStyleUser", "nao-e-bundle")
            }
            service.onNotificationPosted(
                StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 201, null, 0, 0, 0, npeNotif, Process.myUserHandle(), 1_000L),
            )
            assertEquals(previousDiagnostic, settings.lastDiagnostic)
            assertEquals(0, preferences.getInt("op_failures", 0))
            assertFalse(settings.paused)
            assertFalse(service.operationalDispatcherFatalHandled)

            // Bundle corrompido não deve ser relido após parseOutcome(): CountingBadParcelable garante 1 único unparcel
            // e o diagnóstico anterior deve permanecer intacto (Rejected(unsafeIndividualStyle = false)).
            CountingBadParcelable.calls.set(0)
            val badParcelBase = notificationWithCorruptedMessageBundle(CountingBadParcelable())
            service.onNotificationPosted(
                StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 202, null, 0, 0, 0, badParcelBase, Process.myUserHandle(), 1_001L),
            )
            assertEquals(1, CountingBadParcelable.calls.get())
            assertEquals(previousDiagnostic, settings.lastDiagnostic)
            assertFalse(settings.lastDiagnostic.contains("corrompido"))
            assertEquals(0, preferences.getInt("op_failures", 0))
            assertFalse(settings.paused)
            assertFalse(service.operationalDispatcherFatalHandled)

            val wrongPersonNotif = operationalNotification().apply {
                extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Uri.parse("https://example.com/not-a-person"))
            }
            service.onNotificationPosted(
                StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 203, null, 0, 0, 0, wrongPersonNotif, Process.myUserHandle(), 1_002L),
            )
            assertEquals("Notificação sem metadados seguros; nenhum agendamento processado.", settings.lastDiagnostic)
            assertEquals(0, preferences.getInt("op_failures", 0))
            assertFalse(settings.paused)
            assertFalse(service.operationalDispatcherFatalHandled)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test
    fun `OperationalNotificationParser parseOutcome distinguishes unsafe 1to1 rejection from corruption and propagates shortcutId`() {
        val valid = OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, operationalNotification())
        assertTrue(valid is OperationalParseOutcome.Parsed)
        assertEquals(listOf("oi"), (valid as OperationalParseOutcome.Parsed).batch.events.map { it.body })

        val group = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId("chat")
            .setStyle(
                Notification.MessagingStyle(self)
                    .setGroupConversation(true)
                    .addMessage(Notification.MessagingStyle.Message("oi", 1_000L, peer)),
            )
            .build()
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = false),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, group),
        )

        val withTitle = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId("chat")
            .setStyle(
                Notification.MessagingStyle(self)
                    .setGroupConversation(false)
                    .setConversationTitle("Grupo")
                    .addMessage(Notification.MessagingStyle.Message("oi", 1_000L, peer)),
            )
            .build()
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = false),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, withTitle),
        )

        val plain = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Aviso")
            .setContentText("Sem estilo")
            .build()
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = false),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, plain),
        )

        val npeBroken = operationalNotification().apply {
            extras.putString("android.messagingStyleUser", "nao-e-bundle")
        }
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = false),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, npeBroken),
        )

        val badMessages = Notification().apply { extras = extrasWithCorruptedMessages() }
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = false),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, badMessages),
        )

        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = false),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, notificationWithCorruptedMessageBundle()),
        )

        val noShortcutAnon = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setStyle(
                Notification.MessagingStyle(Person.Builder().setName("Loja").build())
                    .setGroupConversation(false)
                    .addMessage(
                        Notification.MessagingStyle.Message(
                            "oi",
                            1_000L,
                            Person.Builder().setName("Anônimo").build(),
                        ),
                    ),
            )
            .build()
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = true),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, noShortcutAnon),
        )

        val wrongPerson = operationalNotification().apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Uri.parse("https://example.com/not-a-person"))
        }
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = true),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, wrongPerson),
        )

        val wrongUri = operationalNotification(body = "1")
        @Suppress("DEPRECATION")
        val wrongUriMsg = wrongUri.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!![0] as Bundle
        wrongUriMsg.remove("type")
        wrongUriMsg.putParcelable("uri", Intent("local.test.wrong.uri"))
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = true),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, wrongUri),
        )

        val twoPeers = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId("chat")
            .setStyle(
                Notification.MessagingStyle(self)
                    .setGroupConversation(false)
                    .addMessage(Notification.MessagingStyle.Message("oi 1", 1_000L, peer))
                    .addMessage(
                        Notification.MessagingStyle.Message(
                            "oi 2",
                            1_001L,
                            Person.Builder().setName("Outro").setKey("peer-2").build(),
                        ),
                    ),
            )
            .build()
        assertEquals(
            OperationalParseOutcome.Rejected(unsafeIndividualStyle = true),
            OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, twoPeers),
        )

        val base = operationalNotification()
        val brokenShortcut = object : Notification() {
            init {
                extras = base.extras
            }

            override fun getShortcutId(): String = throw BadParcelableException("shortcut corrompido")
        }
        assertTrue(
            runCatching { OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, brokenShortcut) }
                .exceptionOrNull() is BadParcelableException,
        )
    }

    @Test
    fun `NotificationParser parseOutcome distinguishes ignored from corrupted and propagates shortcutId`() {
        val valid = NotificationParser.parseOutcome("com.whatsapp.w4b", "chat", legacyNotification(), 1_000L)
        assertTrue(valid is LegacyParseOutcome.Parsed)
        assertEquals("oi", (valid as LegacyParseOutcome.Parsed).message.body)

        val own = legacyNotification(userDisplayName = "Loja", sender = "Loja", body = "eco")
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "chat", own, 1_000L),
        )

        val plain = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Aviso")
            .setContentText("Sem estilo")
            .build()
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "chat", plain, 1_000L),
        )

        val npeBroken = operationalNotification().apply {
            extras.putString("android.messagingStyleUser", "nao-e-bundle")
        }
        assertEquals(
            LegacyParseOutcome.Corrupted,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "chat", npeBroken, 1_000L),
        )

        assertEquals(
            LegacyParseOutcome.Corrupted,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "chat", notificationWithCorruptedMessageBundle(), 1_000L),
        )

        val base = operationalNotification()
        val brokenShortcut = object : Notification() {
            init {
                extras = base.extras
            }

            override fun getShortcutId(): String = throw BadParcelableException("shortcut corrompido")
        }
        assertTrue(
            runCatching { NotificationParser.parseOutcome("com.whatsapp.w4b", "chat", brokenShortcut, 1_000L) }
                .exceptionOrNull() is BadParcelableException,
        )
    }

    @Test(timeout = 30_000)
    fun `legacy onNotificationPosted with corrupted MessagingStyle records safe observation and never increments op_failures`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = false
            testRepliesEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val corrupted = operationalNotification().apply {
                extras.putString("android.messagingStyleUser", "nao-e-bundle")
            }
            controller.get().onNotificationPosted(
                StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 210, null, 0, 0, 0, corrupted, Process.myUserHandle(), 1_000L),
            )
            val observed = awaitObservation { it.contains("incompatíveis") }
            assertEquals(NotificationParser.INCOMPATIBLE_OBSERVATION, observed)
            assertEquals(0, preferences.getInt("op_failures", 0))
            assertFalse(settings.paused)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `legacy onNotificationPosted with corrupted message bundle unparcels once and emits INCOMPATIBLE_OBSERVATION`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = false
            testRepliesEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val corrupted = notificationWithCorruptedMessageBundle(CountingBadParcelable())
            CountingBadParcelable.calls.set(0)
            controller.get().onNotificationPosted(
                StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 211, null, 0, 0, 0, corrupted, Process.myUserHandle(), 1_000L),
            )
            val observed = awaitObservation { it.contains("incompatíveis") }
            assertEquals(NotificationParser.INCOMPATIBLE_OBSERVATION, observed)
            assertEquals(1, CountingBadParcelable.calls.get())
            assertEquals(0, preferences.getInt("op_failures", 0))
            assertFalse(settings.paused)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }
}
