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
import androidx.core.os.BundleCompat
import java.security.MessageDigest

internal const val MAX_OUTBOUND_BODY_LENGTH = 4000

private fun isExtendOrTagCodePoint(cp: Int): Boolean {
    val type = Character.getType(cp)
    return type == Character.NON_SPACING_MARK.toInt() ||
        type == Character.COMBINING_SPACING_MARK.toInt() ||
        type == Character.ENCLOSING_MARK.toInt() ||
        cp in 0xFE00..0xFE0F ||
        cp in 0xE0100..0xE01EF ||
        cp == 0x20E3 ||
        cp in 0xE0020..0xE007F
}

private fun isEmojiSkinToneModifier(cp: Int): Boolean = cp in 0x1F3FB..0x1F3FF

private fun isRegionalIndicator(cp: Int): Boolean = cp in 0x1F1E6..0x1F1FF

private fun countPrecedingRegionalIndicators(text: String, index: Int): Int {
    var count = 0
    var cursor = index
    while (cursor > 0) {
        val prev = Character.codePointBefore(text, cursor)
        if (!isRegionalIndicator(prev)) break
        count += 1
        cursor -= Character.charCount(prev)
    }
    return count
}

/**
 * Calcula o maior índice UTF-16 <= [maxUtf16] que não parte um grafema visível ao meio
 * (pares substitutos, marcas combinantes/NFD, seletores de variação, keycaps, tags,
 * modificadores Fitzpatrick, sequências ZWJ e bandeiras Regional Indicator).
 * Implementação pura em Kotlin (evita `java.text.BreakIterator`, cuja versão do JDK 17
 * parte sequências ZWJ, bandeiras e tons de pele).
 */
internal fun graphemeCutIndex(text: String, maxUtf16: Int): Int {
    if (maxUtf16 <= 0) return 0
    if (maxUtf16 >= text.length) return text.length
    var cut = maxUtf16
    if (Character.isLowSurrogate(text[cut]) && Character.isHighSurrogate(text[cut - 1])) {
        cut -= 1
    }
    while (cut > 0 && Character.isHighSurrogate(text[cut - 1])) {
        cut -= 1
    }
    while (cut > 0) {
        val nextCp = Character.codePointAt(text, cut)
        val prevCp = Character.codePointBefore(text, cut)
        val shouldStepBack = isExtendOrTagCodePoint(nextCp) ||
            isEmojiSkinToneModifier(nextCp) ||
            nextCp == 0x200D ||
            prevCp == 0x200D ||
            (isRegionalIndicator(nextCp) && countPrecedingRegionalIndicators(text, cut) % 2 == 1)
        if (!shouldStepBack) break
        cut -= Character.charCount(prevCp)
    }
    while (cut > 0 && Character.isHighSurrogate(text[cut - 1])) {
        cut -= 1
    }
    return cut
}

/**
 * Corta [text] para no máximo [maxChars] unidades UTF-16 terminando com "…" quando excede o limite,
 * sem partir pares substitutos, acentos combinantes, emojis com tom de pele, sequências ZWJ ou bandeiras.
 */
internal fun truncateWithEllipsis(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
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

    /** Fail closed when a notification cannot distinguish inbound messages from our own replies. */
    fun parse(packageName: String, key: String, notification: Notification, postedAt: Long): IncomingMessage? =
        (parseOutcome(packageName, key, notification, postedAt) as? LegacyParseOutcome.Parsed)?.message

    @Suppress("DEPRECATION", "UNUSED_PARAMETER")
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
        val sender = latest.sender?.toString()?.trim().orEmpty()
        val body = latest.text?.toString()?.trim().orEmpty()
        if (sender.isBlank() || body.isBlank() || latest.timestamp <= 0) return LegacyParseOutcome.Ignored
        if (sender == style.userDisplayName?.toString()?.trim()) return LegacyParseOutcome.Ignored
        val conversation = notification.shortcutId?.takeIf { it.isNotBlank() } ?: key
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
        fun command(value: CharSequence?) = TestReplyProcessor.isTestCommand(value)
        fun yes(value: Boolean) = if (value) "sim" else "não"
        val rawLast = raw.lastOrNull() as? Bundle
        val sender = last?.sender?.toString()?.trim().orEmpty()
        "Leitura segura: ${if (parsed != null) "aceita" else "recusada"}. " +
            "Comando reconhecido: ${yes(command(parsed?.body))}. " +
            "Mensagens Android/compat: ${raw.size}/${style?.messages?.size ?: 0}. " +
            "Último comando Android/compat: ${yes(command(rawLast?.get("text") as? CharSequence))}/${yes(command(last?.text))}. " +
            "Grupo: ${yes(style?.isGroupConversation == true)}; título: ${yes(style?.conversationTitle != null)}; " +
            "remetente ausente: ${yes(sender.isBlank())}; próprio: ${yes(sender.isNotBlank() && sender == style?.userDisplayName?.toString()?.trim())}."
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
