package com.barberflow.app.messaging

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.content.Context
import kotlinx.coroutines.CancellationException
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.os.BundleCompat
import com.barberflow.app.contatos.contactDisplayName
import java.security.MessageDigest

internal const val MAX_OUTBOUND_BODY_LENGTH = 4000

/**
 * Calcula o maior índice UTF-16 <= [maxUtf16] que não parte um cluster de grafema visível ao meio
 * (pares substitutos, marcas combinantes/NFD, ZWNJ, seletores de variação, keycaps, tags,
 * modificadores Fitzpatrick, sequências ZWJ só entre pictogramas e pares de Regional Indicator).
 * Varredura linear O(min(N, max)) baseada nas regras UAX #29 (GB3/GB4/GB9/GB11/GB12/GB13),
 * em Kotlin puro (evita `java.text.BreakIterator`, cuja versão do JDK 17 parte sequências ZWJ,
 * bandeiras e tons de pele).
 */
internal fun graphemeCutIndex(text: String, maxUtf16: Int): Int {
    if (maxUtf16 <= 0 || text.isEmpty()) return 0
    var end = if (text.length <= maxUtf16) {
        text.length
    } else {
        var clusterEnd = 0
        while (clusterEnd < text.length) {
            val nextEnd = nextGraphemeClusterEnd(text, clusterEnd)
            if (nextEnd > maxUtf16) break
            clusterEnd = nextEnd
        }
        clusterEnd
    }
    while (end > 0 && text[end - 1].isHighSurrogate()) {
        end -= 1
    }
    return end
}

private fun nextGraphemeClusterEnd(text: String, start: Int): Int {
    val firstCp = Character.codePointAt(text, start)
    var end = start + Character.charCount(firstCp)
    if (firstCp == '\r'.code) {
        return if (end < text.length && text[end] == '\n') end + 1 else end
    }
    if (isControlOrNewline(firstCp)) {
        return end
    }
    if (isRegionalIndicator(firstCp) && end < text.length) {
        val secondCp = Character.codePointAt(text, end)
        if (isRegionalIndicator(secondCp)) {
            end += Character.charCount(secondCp)
        }
    }
    var canJoinAfterZwj = isZwjJoinablePictograph(firstCp)
    while (end < text.length) {
        val cp = Character.codePointAt(text, end)
        when {
            isGraphemeExtender(cp) -> end += Character.charCount(cp)
            cp == 0x200D -> {
                end += 1
                if (canJoinAfterZwj && end < text.length) {
                    val joined = Character.codePointAt(text, end)
                    if (isZwjJoinablePictograph(joined)) {
                        end += Character.charCount(joined)
                    } else {
                        canJoinAfterZwj = false
                    }
                } else {
                    canJoinAfterZwj = false
                }
            }
            else -> break
        }
    }
    return end
}

private fun isControlOrNewline(codePoint: Int): Boolean =
    codePoint == '\n'.code ||
        when (Character.getType(codePoint)) {
            Character.CONTROL.toInt(),
            Character.LINE_SEPARATOR.toInt(),
            Character.PARAGRAPH_SEPARATOR.toInt(),
            -> true
            else -> false
        }

private fun isRegionalIndicator(codePoint: Int): Boolean =
    codePoint in 0x1F1E6..0x1F1FF

private fun isZwjJoinablePictograph(codePoint: Int): Boolean =
    (codePoint in 0x1F000..0x1FAFF && !isRegionalIndicator(codePoint) && codePoint !in 0x1F3FB..0x1F3FF) ||
        codePoint in 0x2600..0x27BF ||
        codePoint in 0x2B00..0x2BFF ||
        codePoint in 0x2194..0x21AA ||
        codePoint in 0x2300..0x23FF ||
        codePoint in 0x25A0..0x25FF ||
        codePoint == 0x2934 ||
        codePoint == 0x2935 ||
        codePoint == 0x3030 ||
        codePoint == 0x303D ||
        codePoint == 0x3297 ||
        codePoint == 0x3299

private fun isGraphemeExtender(codePoint: Int): Boolean =
    when (Character.getType(codePoint)) {
        Character.NON_SPACING_MARK.toInt(),
        Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt(),
        -> true
        else -> codePoint == 0x200C ||
            codePoint in 0xFE00..0xFE0F ||
            codePoint in 0xE0100..0xE01EF ||
            codePoint in 0x1F3FB..0x1F3FF ||
            codePoint in 0xE0020..0xE007F
    }

/**
 * Corta [text] para no máximo [maxChars] unidades UTF-16 terminando com "…" quando excede o limite,
 * sem partir pares substitutos, acentos combinantes, emojis com tom de pele, sequências ZWJ ou bandeiras.
 */
internal fun truncateWithEllipsis(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return safeTake(text, maxChars)
    if (maxChars == 1) return "…"
    val cut = graphemeCutIndex(text, maxChars - 1)
    return text.substring(0, cut) + "…"
}

/** Guarda final de envio: nenhuma resposta do robô sai com mais de [MAX_OUTBOUND_BODY_LENGTH] caracteres. */
internal fun truncateOutboundBody(body: String): String =
    truncateWithEllipsis(body, MAX_OUTBOUND_BODY_LENGTH)

/** Resultado da leitura legada distinguindo recusa normal de falha de desserialização. */
internal sealed interface LegacyParseOutcome {
    data class Parsed(val message: IncomingMessage) : LegacyParseOutcome
    data object Ignored : LegacyParseOutcome
    data object Corrupted : LegacyParseOutcome
}

object NotificationParser {
    internal const val INCOMPATIBLE_OBSERVATION = "Metadados de notificação incompatíveis; conteúdo omitido."
    private const val MAX_IDENTITY = 1024

    private data class SelfProfile(
        val keys: Set<String>,
        val uris: Set<String>,
        val displayName: String?,
    )

    private sealed interface PlatformUserOutcome {
        data class Ok(val user: Person?) : PlatformUserOutcome
        data object InvalidType : PlatformUserOutcome
    }

    private fun readPlatformUser(notification: Notification): PlatformUserOutcome =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val extras = notification.extras
            if (extras != null && extras.containsKey(Notification.EXTRA_MESSAGING_PERSON)) {
                @Suppress("DEPRECATION")
                val rawUser = extras.get(Notification.EXTRA_MESSAGING_PERSON)
                if (rawUser != null && rawUser !is android.app.Person) {
                    PlatformUserOutcome.InvalidType
                } else {
                    val platformUser = BundleCompat.getParcelable(
                        extras,
                        Notification.EXTRA_MESSAGING_PERSON,
                        android.app.Person::class.java,
                    )
                    PlatformUserOutcome.Ok(
                        if (platformUser == null) {
                            null
                        } else {
                            Person.Builder()
                                .setName(platformUser.name)
                                .setKey(platformUser.key)
                                .setUri(platformUser.uri)
                                .build()
                        },
                    )
                }
            } else {
                PlatformUserOutcome.Ok(null)
            }
        } else {
            PlatformUserOutcome.Ok(null)
        }

    private fun validIdentityKey(key: String?): String? =
        key?.takeIf { it.isNotBlank() && it.length <= MAX_IDENTITY && !OperationalNotificationParser.isNonPersonalJid(it) }

    private fun validIdentityUri(uri: String?): String? =
        uri?.takeIf {
            it.isNotBlank() &&
                it.length <= MAX_IDENTITY &&
                !it.startsWith("name:", ignoreCase = true) &&
                !OperationalNotificationParser.isNonPersonalJid(it)
        }

    private fun normalizedVisibleName(raw: CharSequence?): String? =
        raw?.toString()?.let(::contactDisplayName)?.takeIf(OperationalNotificationParser::hasVisibleBody)

    private fun selfProfile(style: NotificationCompat.MessagingStyle, platformUser: Person?): SelfProfile {
        val compatUser = style.user
        val keys = setOfNotNull(
            validIdentityKey(platformUser?.key),
            validIdentityKey(compatUser.key),
        )
        val uris = setOfNotNull(
            validIdentityUri(platformUser?.uri),
            validIdentityUri(compatUser.uri),
        )
        val displayName = normalizedVisibleName(platformUser?.name) ?: normalizedVisibleName(compatUser.name)
        return SelfProfile(keys, uris, displayName)
    }

    private fun isOwnPerson(person: Person, self: SelfProfile): Boolean {
        val key = person.key
        val uri = person.uri
        val validKey = validIdentityKey(key)
        val validUri = validIdentityUri(uri)
        if ((key != null && validKey == null) ||
            (uri != null && validUri == null && (uri.length > MAX_IDENTITY || !uri.startsWith("name:", ignoreCase = true)))
        ) {
            return false
        }
        if (validKey != null && self.keys.isNotEmpty() && validKey !in self.keys) return false
        if (validUri != null && self.uris.isNotEmpty() && validUri !in self.uris) return false
        if (validKey != null && validKey in self.keys) return true
        if (validUri != null && validUri in self.uris) return true
        if (validKey != null || validUri != null) return false
        val name = normalizedVisibleName(person.name)
        return self.displayName != null && name == self.displayName
    }

    /** Fail closed when a notification cannot distinguish inbound messages from our own replies. */
    fun parse(packageName: String, key: String, notification: Notification, postedAt: Long): IncomingMessage? =
        (parseOutcome(packageName, key, notification, postedAt) as? LegacyParseOutcome.Parsed)?.message

    @Suppress("UNUSED_PARAMETER")
    internal fun parseOutcome(packageName: String, key: String, notification: Notification, postedAt: Long): LegacyParseOutcome {
        if (packageName != "com.whatsapp.w4b" || key.isBlank()) return LegacyParseOutcome.Ignored
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return LegacyParseOutcome.Ignored
        val style = try {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        } catch (_: RuntimeException) {
            return LegacyParseOutcome.Corrupted
        } ?: return LegacyParseOutcome.Ignored
        if (style.isGroupConversation) return LegacyParseOutcome.Ignored
        if (style.conversationTitle != null) return LegacyParseOutcome.Ignored
        val latest = style.messages.lastOrNull() ?: return LegacyParseOutcome.Ignored
        val platformUser = when (
            val outcome = try {
                readPlatformUser(notification)
            } catch (_: RuntimeException) {
                return LegacyParseOutcome.Corrupted
            }
        ) {
            is PlatformUserOutcome.Ok -> outcome.user
            PlatformUserOutcome.InvalidType -> return LegacyParseOutcome.Ignored
        }
        if (OperationalNotificationParser.hasNonPersonalJid(style.user) ||
            (platformUser != null && OperationalNotificationParser.hasNonPersonalJid(platformUser))
        ) {
            return LegacyParseOutcome.Ignored
        }
        val self = selfProfile(style, platformUser)
        val peers = mutableSetOf<Pair<OperationalIdentitySource, String>>()
        var anonymousName: String? = null
        for (message in style.messages) {
            val person = message.person ?: continue
            if (OperationalNotificationParser.hasNonPersonalJid(person)) {
                return LegacyParseOutcome.Ignored
            }
            if (isOwnPerson(person, self)) continue
            val identity = OperationalNotificationParser.personIdentity(person)
            if (identity != null) {
                peers += identity
            } else {
                val msgSender = normalizedVisibleName(person.name) ?: return LegacyParseOutcome.Ignored
                if (self.displayName != null && msgSender == self.displayName) {
                    return LegacyParseOutcome.Ignored
                }
                if (anonymousName != null && anonymousName != msgSender) {
                    return LegacyParseOutcome.Ignored
                }
                anonymousName = msgSender
            }
            if (peers.size > 1 || (anonymousName != null && peers.isNotEmpty())) {
                return LegacyParseOutcome.Ignored
            }
        }
        val latestPerson = latest.person ?: return LegacyParseOutcome.Ignored
        if (isOwnPerson(latestPerson, self)) return LegacyParseOutcome.Ignored
        val sender = normalizedVisibleName(latestPerson.name) ?: return LegacyParseOutcome.Ignored
        val body = latest.text?.toString()?.trim().orEmpty()
        if (!OperationalNotificationParser.hasVisibleBody(body) || latest.timestamp <= 0) {
            return LegacyParseOutcome.Ignored
        }
        val shortcut = notification.shortcutId
        if (shortcut != null && OperationalNotificationParser.isNonPersonalJid(shortcut)) {
            return LegacyParseOutcome.Ignored
        }
        val conversation = shortcut?.takeIf { it.isNotBlank() } ?: key
        // Length prefixes make the encoding unambiguous even if a message includes separators.
        val identity = listOf(conversation, sender, body, latest.timestamp.toString())
            .joinToString("") { "${it.length}:$it" }
        return LegacyParseOutcome.Parsed(IncomingMessage(digest(identity), conversation, sender, body, latest.timestamp))
    }

    internal fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** Bounded support metadata only: never include text, names, keys or exception messages. */
    @Suppress("DEPRECATION")
    internal fun observation(notification: Notification, parsed: IncomingMessage?): String = try {
        val raw = notification.extras?.let {
            BundleCompat.getParcelableArray(it, Notification.EXTRA_MESSAGES, Parcelable::class.java)
        }.orEmpty()
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        val last = style?.messages?.lastOrNull()
        val self = if (style != null) {
            val platformUser = (readPlatformUser(notification) as? PlatformUserOutcome.Ok)?.user
            selfProfile(style, platformUser)
        } else {
            null
        }
        fun command(value: CharSequence?) = TestReplyProcessor.isTestCommand(value)
        fun yes(value: Boolean) = if (value) "sim" else "não"
        val rawLast = raw.lastOrNull() as? Bundle
        val lastPerson = last?.person
        val sender = normalizedVisibleName(lastPerson?.name)
        val own = lastPerson != null && self != null && isOwnPerson(lastPerson, self)
        "Leitura segura: ${if (parsed != null) "aceita" else "recusada"}. " +
            "Comando reconhecido: ${yes(command(parsed?.body))}. " +
            "Mensagens Android/compat: ${raw.size}/${style?.messages?.size ?: 0}. " +
            "Último comando Android/compat: ${yes(command(rawLast?.get("text") as? CharSequence))}/${yes(command(last?.text))}. " +
            "Grupo: ${yes(style?.isGroupConversation == true)}; título: ${yes(style?.conversationTitle != null)}; " +
            "remetente ausente: ${yes(sender == null)}; próprio: ${yes(own)}."
    } catch (_: RuntimeException) {
        INCOMPATIBLE_OBSERVATION
    }

    private const val WHATSAPP_BUSINESS_PACKAGE = "com.whatsapp.w4b"

    fun replyAction(notification: Notification): Pair<Notification.Action, RemoteInput>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val currentUser = Process.myUserHandle()
        for (action in notification.actions.orEmpty().filterNotNull()) {
            if (action.semanticAction != Notification.Action.SEMANTIC_ACTION_REPLY) continue
            val pending = action.actionIntent ?: continue
            val creatorPackage = try {
                pending.creatorPackage
            } catch (_: RuntimeException) {
                continue
            }
            if (creatorPackage != WHATSAPP_BUSINESS_PACKAGE) continue
            val creator = try {
                pending.creatorUserHandle
            } catch (_: RuntimeException) {
                null
            } ?: continue
            if (creator != currentUser) continue
            val input = action.remoteInputs.orEmpty().filterNotNull()
                .firstOrNull { it.allowFreeFormInput && !it.resultKey.isNullOrBlank() }
                ?: continue
            return action to input
        }
        return null
    }

    fun reply(context: Context, action: Notification.Action, input: RemoteInput, body: String): SendResult = try {
        val safeBody = truncateOutboundBody(body)
        val intent = Intent()
        RemoteInput.addResultsToIntent(arrayOf(input), intent, Bundle().apply { putCharSequence(input.resultKey, safeBody) })
        action.actionIntent.send(context, 0, intent)
        SendResult.Sent
    } catch (_: PendingIntent.CanceledException) {
        // O Android recusa a PendingIntent cancelada antes de entregar qualquer coisa: o WhatsApp trocou a notificação
        // entre a leitura e o envio. É corrida (nada saiu, pode tentar de novo com a notificação nova), não falha do aparelho.
        SendResult.Unavailable("Notificação substituída")
    } catch (_: SecurityException) {
        SendResult.Failed("A resposta não foi autorizada pelo Android")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        // Dispatch may already have started. Never retry an uncertain external effect.
        SendResult.Failed("Falha na ação Android; resultado incerto, sem reenvio automático")
    }
}

/** A notification action is ephemeral; the caller must supply the current notification. */
class AndroidMessagingAdapter(context: Context, private val notificationFor: (String) -> Notification?) : MessagingAdapter {
    private val applicationContext = context.applicationContext
    override suspend fun send(conversationId: String, body: String): SendResult {
        val notification = try {
            notificationFor(conversationId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null
        } ?: return SendResult.Unavailable("Notificação indisponível")
        val (action, input) = try {
            NotificationParser.replyAction(notification)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null
        } ?: return SendResult.Unavailable("Sem ação de resposta")
        return NotificationParser.reply(applicationContext, action, input, body)
    }
}
