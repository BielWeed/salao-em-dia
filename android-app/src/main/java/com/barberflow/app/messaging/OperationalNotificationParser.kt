package com.barberflow.app.messaging

import android.app.Notification
import android.app.RemoteInput
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.os.RemoteException
import android.os.UserHandle
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.os.BundleCompat
import com.barberflow.app.contatos.contactDisplayName
import com.barberflow.app.conversation.REFUSAL_SIGNS
import com.barberflow.app.contatos.isIgnoredNameProbeCodePoint
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.util.Locale

enum class OperationalIdentitySource { SHORTCUT, PERSON_KEY, PERSON_URI }
data class OperationalEvent(
    val eventKey: String,
    val body: String,
    val timestamp: Long,
    val own: Boolean,
    val media: Boolean = false,
    /**
     * `media` veio SO do texto (começa com um marcador do WhatsApp, como "📷 Foto" ou "📍 ..."), sem anexo real na notificação
     * (nenhum mime/uri). Texto não prova anexo: o eco de uma resposta do robô que COMEÇA com um marcador cai aqui, e o
     * processador compara o texto com a fila antes de tratá-lo como fala do dono. `false` = anexo real (ou não é mídia).
     */
    val mediaFromBodyOnly: Boolean = false,
) {
    init {
        require(!mediaFromBodyOnly || media) { "mediaFromBodyOnly exige media" }
    }
}
data class OperationalBatch(
    val identityHash: String,
    val identitySource: OperationalIdentitySource,
    val displayLabel: String,
    val events: List<OperationalEvent>,
)

/** Corpos exatos que o WhatsApp usa para mídia ou mensagem apagada (em minúsculas, sem `\uFE0E`/`\uFE0F` nem ponto final). */
internal val WHATSAPP_NON_TEXT_EXACT_BODIES = setOf(
    "gif",
    "\uD83D\uDC7E gif", // 👾 GIF
    "mensagem apagada",
    "esta mensagem foi apagada",
    "você apagou esta mensagem",
    "voce apagou esta mensagem",
    "this message was deleted",
    "you deleted this message",
    "se eliminó este mensaje",
    "eliminaste este mensaje",
    "mensaje eliminado",
    "esta mensagem foi eliminada",
    "eliminaste esta mensagem",
    "apagou esta mensagem",
)

/** O WhatsApp varia a frase ("apagada pelo admin Bia", "Bia apagou esta mensagem"): basta falar de apagar E de mensagem. */
private val SPEAKS_OF_DELETING = Regex("""\b(?:apagad\w*|apagou|deleted|eliminad\w*|eliminaste|eliminou|eliminó)""")
private val SPEAKS_OF_MESSAGE = Regex("""\b(?:mensage\w*|message|mensaje)""")

/** Corta [text] para no máximo [maxChars] unidades UTF-16 sem partir grafemas visíveis (emojis, ZWJ, bandeiras, acentos combinantes). */
internal fun safeTake(text: String, maxChars: Int): String {
    if (maxChars <= 0 || text.isEmpty()) return ""
    return text.substring(0, graphemeCutIndex(text, maxChars))
}

/** Resultado da leitura operacional sem obrigar o chamador a reler um `Bundle` possivelmente corrompido. */
internal sealed interface OperationalParseOutcome {
    data class Parsed(val batch: OperationalBatch) : OperationalParseOutcome
    data class Rejected(val unsafeIndividualStyle: Boolean) : OperationalParseOutcome
}

/** Resultado da busca de ação de resposta separando ausência real de falha transitória de IPC. */
internal sealed interface OperationalReplyActionOutcome {
    data class Found(val action: Notification.Action, val remoteInput: RemoteInput) : OperationalReplyActionOutcome
    data object Missing : OperationalReplyActionOutcome
    data object TransientIpcFailure : OperationalReplyActionOutcome
}

object OperationalNotificationParser {
    private const val PACKAGE = "com.whatsapp.w4b"
    private const val MAX_EVENTS = 25
    private const val MAX_BODY = 4096
    internal const val MAX_IDENTITY = 1024
    private const val HEX_DIGITS = "0123456789abcdef"

    internal data class SelfProfile(
        val keys: Set<String>,
        val uris: Set<String>,
        val displayName: String?,
    ) {
        val hasIdentity: Boolean get() = keys.isNotEmpty() || uris.isNotEmpty()
    }

    private data class ParsedMessage(
        val body: String,
        val timestamp: Long,
        val own: Boolean,
        val media: Boolean,
        val mediaFromBodyOnly: Boolean,
    )

    private const val DELETED_PREFIX = "\uD83D\uDEAB" // 🚫 Mensagem apagada

    private val NON_TEXT_PREFIXES = listOf(
        "\uD83D\uDCF7", // 📷 Foto
        "\uD83C\uDFA5", // 🎥 Vídeo
        "\uD83D\uDCF9", // 📹 Vídeo
        "\uD83C\uDF9E", // 🎞 GIF
        "\uD83D\uDC7E", // 👾 GIF
        "\uD83C\uDFA4", // 🎤 Mensagem de voz
        "\uD83C\uDFB5", // 🎵 Áudio
        "\uD83C\uDFA7", // 🎧 Áudio
        "\uD83D\uDC9F", // 💟 Figurinha
        "\uD83D\uDCC4", // 📄 Documento
        "\uD83D\uDCCA", // 📊 Enquete
        "\uD83D\uDCCD", // 📍 Localização
        "\uD83D\uDC64", // 👤 Contato
        "\uD83D\uDC65", // 👥 Contatos
        "\uD83D\uDCDE", // 📞 Chamada
        DELETED_PREFIX,
    )

    private val REACTION_PREFIX = Regex(
        "^(?:reagiu\\s+com\\s+\\S+\\s+[aà]|reacted\\s+\\S+\\s+to|reaccion[oó]\\s+con\\s+\\S+\\s+a)(?::|\\s+[\"\u201C\u00AB])",
    )

    /** O emoji da reação: keycap (`1️⃣`, `#️⃣`, `*️⃣`) ou nem letra, nem número, nem pontuação de quem digita ("Reagiu com ... a pomada" é o cliente falando). */
    private const val REACTION_EMOJI = "(?:[0-9#*]\\u20E3|[^\\p{L}\\p{N}\\s!-/:-@\\[-`\\{-~\u2013\u2014\u2026])+"

    /** Reação a foto, vídeo ou áudio vem sem aspas: "Reagiu com 👍 a uma foto". */
    private val MEDIA_REACTION_PREFIX = Regex(
        "^(?:reagiu\\s+com\\s+$REACTION_EMOJI\\s+(?:a|à|ao|às|aos)|reacted\\s+$REACTION_EMOJI\\s+to|" +
            "reaccion[oó]\\s+con\\s+$REACTION_EMOJI\\s+(?:a|al))\\s+\\S",
    )

    /** Metadata identifies an app conversation, not an authenticated customer. A local binding is still required. */
    fun parse(packageName: String, profileSerial: Long, notification: Notification): OperationalBatch? =
        (parseOutcome(packageName, profileSerial, notification) as? OperationalParseOutcome.Parsed)?.batch

    internal fun parseOutcome(packageName: String, profileSerial: Long, notification: Notification): OperationalParseOutcome {
        if (packageName != PACKAGE || profileSerial < 0 || notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) {
            return OperationalParseOutcome.Rejected(unsafeIndividualStyle = false)
        }
        val rawMessages = try {
            notification.extras?.let {
                BundleCompat.getParcelableArray(it, Notification.EXTRA_MESSAGES, Parcelable::class.java)
            }
        } catch (_: RuntimeException) {
            return OperationalParseOutcome.Rejected(unsafeIndividualStyle = false)
        }
        if (rawMessages != null && rawMessages.size > MAX_EVENTS) {
            return OperationalParseOutcome.Rejected(unsafeIndividualStyle = false)
        }
        val style = try {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        } catch (_: RuntimeException) {
            return OperationalParseOutcome.Rejected(unsafeIndividualStyle = false)
        } ?: return OperationalParseOutcome.Rejected(unsafeIndividualStyle = false)
        if (style.isGroupConversation || style.conversationTitle != null) {
            return OperationalParseOutcome.Rejected(unsafeIndividualStyle = false)
        }
        val messages = style.messages
        if (messages.isEmpty() || messages.size > MAX_EVENTS) {
            return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
        }
        val shortcut = notification.shortcutId
        if (shortcut != null && (shortcut.isBlank() || shortcut.length > MAX_IDENTITY || isNonPersonalJid(shortcut))) {
            return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
        }
        // Core 1.15's compat extractor restores only the display name for platform-built styles.
        val platformUser = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val extras = notification.extras
                if (extras != null && extras.containsKey(Notification.EXTRA_MESSAGING_PERSON)) {
                    @Suppress("DEPRECATION")
                    val rawUser = extras.get(Notification.EXTRA_MESSAGING_PERSON)
                    if (rawUser != null && rawUser !is android.app.Person) {
                        return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
                    }
                    BundleCompat.getParcelable(extras, Notification.EXTRA_MESSAGING_PERSON, android.app.Person::class.java)
                        ?.let {
                            Person.Builder().setName(it.name).setKey(it.key).setUri(it.uri).build()
                        }
                } else {
                    null
                }
            } catch (_: RuntimeException) {
                return OperationalParseOutcome.Rejected(unsafeIndividualStyle = false)
            }
        } else {
            null
        }
        if (hasNonPersonalJid(style.user) || (platformUser != null && hasNonPersonalJid(platformUser))) {
            return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
        }
        val self = selfProfile(style, platformUser)
        val selfName = self.displayName
        val peers = mutableSetOf<Pair<OperationalIdentitySource, String>>()
        var label = "Conversa"
        val parsed = mutableListOf<ParsedMessage>()
        var anonymousName: String? = null
        val alignedRaw = rawMessages?.takeIf { it.size == messages.size }
        for ((index, message) in messages.withIndex()) {
            val rawBundle = alignedRaw?.get(index) as? Bundle
            val rawMime = try {
                rawBundle?.getString("type")
            } catch (_: RuntimeException) {
                return OperationalParseOutcome.Rejected(unsafeIndividualStyle = false)
            }
            val rawUri = try {
                if (rawBundle != null && rawBundle.containsKey("uri")) {
                    @Suppress("DEPRECATION")
                    val rawValue = rawBundle.get("uri")
                    if (rawValue != null && rawValue !is Uri) {
                        return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
                    }
                    BundleCompat.getParcelable(rawBundle, "uri", Uri::class.java)
                } else {
                    null
                }
            } catch (_: RuntimeException) {
                return OperationalParseOutcome.Rejected(unsafeIndividualStyle = false)
            }
            val hasMediaData = message.dataMimeType != null || message.dataUri != null || rawMime != null || rawUri != null
            if (message.timestamp <= 0) return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
            val person = message.person
            if (person != null && hasNonPersonalJid(person)) return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
            val identity = person?.let { personIdentity(it) }
            val senderName = person?.let { normalizedVisibleName(it.name) }
            val own = person == null || isOwnPerson(person, self)
            if (!own) {
                if (identity == null) {
                    // WhatsApp omits key/uri for a sender it has not linked to a phonebook contact (new chats),
                    // and may also omit key/uri on the self Person (leaving only its display name, e.g. "Você").
                    // The conversation shortcut still identifies the 1:1 chat while our own messages stay
                    // distinguishable through either a self identity or a non-empty self display name.
                    if (shortcut == null || (!self.hasIdentity && selfName.isNullOrEmpty())) {
                        return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
                    }
                    // One anonymous sender per batch, always named and never with our own name: anything else is ambiguous.
                    if (selfName.isNullOrEmpty() || senderName.isNullOrEmpty() || senderName == selfName) {
                        return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
                    }
                    if (anonymousName != null && anonymousName != senderName) {
                        return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
                    }
                    anonymousName = senderName
                } else {
                    peers += identity
                }
                if (peers.size > 1 || (anonymousName != null && peers.isNotEmpty())) {
                    return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
                }
                person?.name?.toString()?.let { safeTake(it, 160) }?.takeIf(::hasVisibleBody)?.let { label = it }
            }
            val fullBody = message.text?.toString()
            // Mensagem do cliente acima de MAX_BODY é ignorada sozinha, sem derrubar o lote nem as mensagens curtas dele.
            // Fala própria acima de MAX_BODY nunca é eco do robô (todo envio sai com no máximo MAX_OUTBOUND_BODY_LENGTH):
            // é o dono escrevendo. Ela segue cortada, para o robô reconhecer a fala do dono e se calar.
            if (fullBody != null && fullBody.length > MAX_BODY && !own) continue
            val rawBody = fullBody?.let { if (it.length > MAX_BODY) truncateWithEllipsis(it, MAX_BODY) else it }
            val body = rawBody?.takeIf(::hasVisibleBody)
                ?: if (hasMediaData) {
                    (message.dataMimeType ?: rawMime)?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_BODY } ?: "media"
                } else if (!own) {
                    // Mensagem vazia/só espaços invisíveis do cliente (ou anexo sem mime/uri) é ignorada sozinha,
                    // sem derrubar o lote. Fala própria sem texto/mime falha fechado para não responder por cima do dono.
                    continue
                } else {
                    return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
                }
            val media = hasMediaData || isNonTextBody(body, own)
            // Anexo real = a notificação traz mime/uri (hasMediaData). Só o texto parecer mídia não conta como anexo.
            parsed += ParsedMessage(body, message.timestamp, own, media, mediaFromBodyOnly = media && !hasMediaData)
        }
        if (parsed.isEmpty()) return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
        val source = if (shortcut != null) OperationalIdentitySource.SHORTCUT else peers.singleOrNull()?.first
            ?: return OperationalParseOutcome.Rejected(unsafeIndividualStyle = true)
        val value = shortcut ?: peers.single().second
        val conversation = "wa:" + digest(packageName, profileSerial.toString(), source.name, value)
        val events = parsed.sortedBy { it.timestamp }.map { (body, timestamp, own, media, mediaFromBodyOnly) ->
            OperationalEvent(
                digest(conversation, timestamp.toString(), own.toString(), body),
                body,
                timestamp,
                own,
                media,
                mediaFromBodyOnly,
            )
        }.groupBy { it.eventKey }.values.map { group ->
            val first = group.first()
            if (group.size == 1) {
                first
            } else {
                val mergedMedia = group.any { it.media }
                first.copy(
                    media = mergedMedia,
                    mediaFromBodyOnly = mergedMedia && group.all { it.mediaFromBodyOnly },
                )
            }
        }
        return OperationalParseOutcome.Parsed(OperationalBatch(conversation, source, label, events))
    }

    /** Por code point: letra estilizada ("𝗛𝗼𝗷𝗲") ocupa dois `Char`, e nenhum dos dois sozinho conta como letra. */
    private fun hasLetterOrDigitCodePoint(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (Character.isLetterOrDigit(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    /** "🚫 hoje não consigo ir" é recado do cliente. Só é mensagem apagada o 🚫 sozinho ou com uma frase que fala de apagar mensagem. */
    private fun isTypedForbiddenSign(trimmed: String): Boolean {
        if (!trimmed.startsWith(DELETED_PREFIX)) return false
        val rest = trimmed.removePrefix(DELETED_PREFIX).trim(::isBlankOrVariation).lowercase(Locale.ROOT)
        return hasLetterOrDigitCodePoint(rest) && !(SPEAKS_OF_DELETING.containsMatchIn(rest) && SPEAKS_OF_MESSAGE.containsMatchIn(rest))
    }

    /** Identificadores de grupo, lista de transmissão ou canal não podem ser tratados como conversa 1:1. */
    private val NON_PERSONAL_JID_MARKERS = listOf("@g.us", "@broadcast", "@newsletter")

    internal fun isNonPersonalJid(raw: String): Boolean {
        val normalized = stripOperationalProbeCodePoints(raw)
            .filterNot { it.isISOControl() }
            .trim { it.isWhitespace() || Character.isSpaceChar(it) || it <= '\u0020' }
            .lowercase(Locale.ROOT)
        return NON_PERSONAL_JID_MARKERS.any { normalized.contains(it) }
    }

    internal fun hasNonPersonalJid(person: Person): Boolean {
        val key = person.key
        val uri = person.uri
        return (key != null && isNonPersonalJid(key)) || (uri != null && isNonPersonalJid(uri))
    }

    private fun isBlankOrVariation(c: Char): Boolean =
        c.isISOControl() ||
            c.isWhitespace() ||
            Character.isSpaceChar(c) ||
            c == '\u00A0' || c == '\u2007' || c == '\u202F' || c == '\uFE0E' || c == '\uFE0F'

    /** Estende [isIgnoredNameProbeCodePoint] com seletores de variação suplementares VS17–VS256 (`Mn`, não `Cf`). */
    private fun isIgnoredOperationalProbeCodePoint(cp: Int): Boolean =
        cp in 0xE0100..0xE01EF || isIgnoredNameProbeCodePoint(cp)

    private fun stripOperationalProbeCodePoints(value: String, preserveKeycap: Boolean = false): String =
        buildString(value.length) {
            var i = 0
            while (i < value.length) {
                val cp = Character.codePointAt(value, i)
                val count = Character.charCount(cp)
                if ((preserveKeycap && cp == 0x20E3) || !isIgnoredOperationalProbeCodePoint(cp)) {
                    append(value, i, i + count)
                }
                i += count
            }
        }

    /**
     * Indica se [body] contém conteúdo visível após ignorar marcas invisíveis/bidi, ZWJ, seletores de variação
     * (incluindo VS17–VS256 `U+E0100..U+E01EF`), fillers invisíveis e tags Unicode (`Cf`) via
     * [isIgnoredOperationalProbeCodePoint] (preservados no `rawBody` original para não quebrar emojis ZWJ/bandeiras),
     * além de caracteres de controle (`\p{Cc}`) e espaços (incluindo NBSP, figure space e narrow NBSP).
     */
    internal fun hasVisibleBody(body: String): Boolean =
        stripOperationalProbeCodePoints(body).any { !isBlankOrVariation(it) }

    /**
     * Remove os code points ignorados de [isIgnoredOperationalProbeCodePoint] preservando `U+20E3` (keycap),
     * usado apenas na sondagem de [isNonTextBody] sem alterar o `rawBody` devolvido no evento.
     */
    private fun stripNonTextProbeCodePoints(value: String): String =
        stripOperationalProbeCodePoints(value, preserveKeycap = true)

    /** Reação que não traz pedido nenhum ("Reagiu com 👍 a: ..."). A de recusa (👎, ❌) conta como fala da cliente. */
    internal fun isPlainReaction(body: String): Boolean {
        val normalized = stripInvisibleChars(body.trim { it.isWhitespace() || isInvisibleChar(it) }).lowercase(Locale.ROOT)
        val reaction = REACTION_PREFIX.find(normalized) ?: MEDIA_REACTION_PREFIX.find(normalized) ?: return false
        return REFUSAL_SIGNS.none { it in reaction.value }
    }

    private fun isNonTextBody(body: String, own: Boolean): Boolean {
        val trimmed = stripNonTextProbeCodePoints(body).trim(::isBlankOrVariation)
        if (trimmed.isEmpty()) return false
        // A mensagem da própria barbearia fica como está: o eco do robô é reconhecido a partir dela.
        if (!own && isTypedForbiddenSign(trimmed)) return false
        if (NON_TEXT_PREFIXES.any { trimmed.startsWith(it) }) return true
        val normalized = trimmed.trimEnd('.').lowercase(Locale.ROOT)
        return normalized in WHATSAPP_NON_TEXT_EXACT_BODIES || REACTION_PREFIX.containsMatchIn(normalized) ||
            MEDIA_REACTION_PREFIX.containsMatchIn(normalized)
    }

    internal fun validIdentityKey(key: String?): String? =
        key?.takeIf { it.isNotBlank() && it.length <= MAX_IDENTITY && !isNonPersonalJid(it) }

    internal fun validIdentityUri(uri: String?): String? =
        uri?.takeIf {
            it.isNotBlank() &&
                it.length <= MAX_IDENTITY &&
                !it.startsWith("name:", ignoreCase = true) &&
                !isNonPersonalJid(it)
        }

    internal fun normalizedVisibleName(raw: CharSequence?): String? =
        raw?.toString()?.let(::contactDisplayName)?.takeIf(::hasVisibleBody)

    internal fun selfProfile(style: NotificationCompat.MessagingStyle, platformUser: Person?): SelfProfile {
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

    internal fun isOwnPerson(person: Person, self: SelfProfile): Boolean {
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

    internal fun personIdentity(person: Person): Pair<OperationalIdentitySource, String>? {
        // Do not synthesize Person's legacy name URI: display names are never stable identity.
        val key = person.key
        val uri = person.uri
        if ((key != null && (key.isBlank() || key.length > MAX_IDENTITY || isNonPersonalJid(key))) ||
            (uri != null && (uri.isBlank() || uri.length > MAX_IDENTITY || isNonPersonalJid(uri)))) return null
        return when {
            key != null -> OperationalIdentitySource.PERSON_KEY to key
            uri != null && !uri.startsWith("name:", ignoreCase = true) -> OperationalIdentitySource.PERSON_URI to uri
            else -> null
        }
    }

    private fun digest(vararg values: String): String {
        val encoded = values.joinToString("") { "${it.length}:$it" }
        val bytes = MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray(Charsets.UTF_8))
        val chars = CharArray(bytes.size * 2)
        for (index in bytes.indices) {
            val value = bytes[index].toInt() and 0xFF
            chars[index * 2] = HEX_DIGITS[value ushr 4]
            chars[index * 2 + 1] = HEX_DIGITS[value and 0x0F]
        }
        return String(chars)
    }

    fun replyAction(
        packageName: String,
        profileSerial: Long,
        notification: Notification,
        profileSerialForUser: (UserHandle) -> Long,
    ): Pair<Notification.Action, RemoteInput>? =
        (replyActionOutcome(packageName, profileSerial, notification, profileSerialForUser) as? OperationalReplyActionOutcome.Found)
            ?.let { it.action to it.remoteInput }

    internal fun replyActionOutcome(
        packageName: String,
        profileSerial: Long,
        notification: Notification,
        profileSerialForUser: (UserHandle) -> Long,
    ): OperationalReplyActionOutcome {
        if (packageName != PACKAGE || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return OperationalReplyActionOutcome.Missing
        }
        if (profileSerial < 0L) return OperationalReplyActionOutcome.TransientIpcFailure
        var transientIpcFailure = false
        for (action in notification.actions.orEmpty().filterNotNull()) {
            if (action.semanticAction != Notification.Action.SEMANTIC_ACTION_REPLY) continue
            val pending = action.actionIntent ?: continue
            val creatorPackage = try {
                pending.creatorPackage
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RemoteException) {
                transientIpcFailure = true
                continue
            } catch (_: RuntimeException) {
                transientIpcFailure = true
                continue
            }
            if (creatorPackage != packageName) continue
            val creator = try {
                pending.creatorUserHandle
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RemoteException) {
                transientIpcFailure = true
                continue
            } catch (_: RuntimeException) {
                transientIpcFailure = true
                continue
            } ?: continue
            val serial = try {
                profileSerialForUser(creator)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RemoteException) {
                transientIpcFailure = true
                continue
            } catch (_: RuntimeException) {
                transientIpcFailure = true
                continue
            }
            if (serial < 0L) {
                transientIpcFailure = true
                continue
            }
            if (serial != profileSerial) continue
            val input = action.remoteInputs.orEmpty().filterNotNull()
                .firstOrNull { it.allowFreeFormInput && !it.resultKey.isNullOrBlank() } ?: continue
            return OperationalReplyActionOutcome.Found(action, input)
        }
        return if (transientIpcFailure) {
            OperationalReplyActionOutcome.TransientIpcFailure
        } else {
            OperationalReplyActionOutcome.Missing
        }
    }
}
