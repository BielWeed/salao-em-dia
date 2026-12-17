package com.barberflow.app.messaging

import android.app.Notification
import android.app.RemoteInput
import android.os.Build
import android.os.UserHandle
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import java.security.MessageDigest

enum class OperationalIdentitySource { SHORTCUT, PERSON_KEY, PERSON_URI }
data class OperationalEvent(val eventKey: String, val body: String, val timestamp: Long, val own: Boolean)
data class OperationalBatch(
    val identityHash: String,
    val identitySource: OperationalIdentitySource,
    val displayLabel: String,
    val events: List<OperationalEvent>,
)

object OperationalNotificationParser {
    private const val PACKAGE = "com.whatsapp.w4b"
    private const val MAX_EVENTS = 25
    private const val MAX_BODY = 4096
    private const val MAX_IDENTITY = 1024

    /** Metadata identifies an app conversation, not an authenticated customer. A local binding is still required. */
    fun parse(packageName: String, profileSerial: Long, notification: Notification): OperationalBatch? {
        if (packageName != PACKAGE || profileSerial < 0 || notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        @Suppress("DEPRECATION")
        val rawMessages = notification.extras?.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (rawMessages != null && rawMessages.size > MAX_EVENTS) return null
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification) ?: return null
        if (style.isGroupConversation || style.conversationTitle != null) return null
        val messages = style.messages
        if (messages.isEmpty() || messages.size > MAX_EVENTS) return null
        val shortcut = notification.shortcutId
        if (shortcut != null && (shortcut.isBlank() || shortcut.length > MAX_IDENTITY)) return null
        // Core 1.15's compat extractor restores only the display name for platform-built styles.
        val identityUser = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            val platformUser = notification.extras.getParcelable<android.app.Person>(Notification.EXTRA_MESSAGING_PERSON)
            if (platformUser == null) style.user else Person.Builder().setName(platformUser.name)
                .setKey(platformUser.key).setUri(platformUser.uri).build()
        } else style.user
        val self = personIdentity(identityUser)
        val selfName = identityUser.name?.toString()?.trim()
        val peers = mutableSetOf<Pair<OperationalIdentitySource, String>>()
        var label = "Conversa"
        val parsed = mutableListOf<Triple<String, Long, Boolean>>()
        var anonymousName: String? = null
        for (message in messages) {
            val body = message.text?.toString() ?: return null
            if (body.isBlank() || body.length > MAX_BODY || message.timestamp <= 0) return null
            val person = message.person
            val identity = person?.let { personIdentity(it) }
            val senderName = person?.name?.toString()?.trim()
            val own = person == null ||
                (self != null && identity == self) ||
                (self == null && identity == null && !selfName.isNullOrEmpty() && senderName == selfName)
            if (!own) {
                if (identity == null) {
                    // WhatsApp omits key/uri for a sender it has not linked to a phonebook contact (new chats),
                    // and may also omit key/uri on the self Person (leaving only its display name, e.g. "Você").
                    // The conversation shortcut still identifies the 1:1 chat while our own messages stay
                    // distinguishable through either a self identity or a non-empty self display name.
                    if (shortcut == null || (self == null && selfName.isNullOrEmpty())) return null
                    // One anonymous sender per batch, always named and never with our own name: anything else is ambiguous.
                    if (selfName.isNullOrEmpty() || senderName.isNullOrEmpty() || senderName == selfName) return null
                    if (anonymousName != null && anonymousName != senderName) return null
                    anonymousName = senderName
                } else {
                    peers += identity
                }
                if (peers.size > 1 || (anonymousName != null && peers.isNotEmpty())) return null
                label = person?.name?.toString()?.take(160)?.takeIf { it.isNotBlank() } ?: "Conversa"
            }
            parsed += Triple(body, message.timestamp, own)
        }
        val source = if (shortcut != null) OperationalIdentitySource.SHORTCUT else peers.singleOrNull()?.first ?: return null
        val value = shortcut ?: peers.single().second
        val conversation = "wa:" + digest(packageName, profileSerial.toString(), source.name, value)
        val events = parsed.sortedBy { it.second }.map { (body, timestamp, own) ->
            OperationalEvent(digest(conversation, timestamp.toString(), own.toString(), body), body, timestamp, own)
        }.distinctBy { it.eventKey }
        return OperationalBatch(conversation, source, label, events)
    }

    private fun personIdentity(person: Person): Pair<OperationalIdentitySource, String>? {
        // Do not synthesize Person's legacy name URI: display names are never stable identity.
        val key = person.key
        val uri = person.uri
        if ((key != null && (key.isBlank() || key.length > MAX_IDENTITY)) ||
            (uri != null && (uri.isBlank() || uri.length > MAX_IDENTITY))) return null
        return when {
            key != null -> OperationalIdentitySource.PERSON_KEY to key
            uri != null && !uri.startsWith("name:", ignoreCase = true) -> OperationalIdentitySource.PERSON_URI to uri
            else -> null
        }
    }

    private fun digest(vararg values: String): String {
        val encoded = values.joinToString("") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun replyAction(
        packageName: String,
        profileSerial: Long,
        notification: Notification,
        profileSerialForUser: (UserHandle) -> Long,
    ): Pair<Notification.Action, RemoteInput>? {
        if (packageName != PACKAGE || profileSerial < 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        for (action in notification.actions.orEmpty()) {
            if (action.semanticAction != Notification.Action.SEMANTIC_ACTION_REPLY) continue
            val pending = action.actionIntent ?: continue
            if (pending.creatorPackage != packageName) continue
            val creator = pending.creatorUserHandle ?: continue
            val serial = try { profileSerialForUser(creator) } catch (_: RuntimeException) { continue }
            if (serial != profileSerial) continue
            val input = action.remoteInputs.orEmpty().firstOrNull { it.allowFreeFormInput && it.resultKey.isNotBlank() } ?: continue
            return action to input
        }
        return null
    }
}
