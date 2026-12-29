package com.barberflow.app.conversation

import com.barberflow.app.barbearia.SEARCH_WHITESPACE
import com.barberflow.app.barbearia.trimUnicodeSpaces
import com.barberflow.app.contatos.stripIgnoredNameProbeCodePoints
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.effectivePriceCents
import com.barberflow.app.data.businessNameOf
import com.barberflow.app.data.normalizeBusinessName
import com.barberflow.app.data.resolveStoreTimeZone
import com.barberflow.app.messaging.truncateWithEllipsis
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val PHONE_DIGIT_RUN = Regex("\\d{4,}")
private val INVISIBLE_MARKS = Regex("[\\u00AD\\u061C\\u200B\\u200C\\u200E\\u200F\\u202A-\\u202E\\u2060\\u2063\\u2066-\\u2069\\uFEFF]+")
private val INLINE_CONTROL_CHARS = Regex("[\\u0000-\\u0008\\u000E-\\u001F\\u007F-\\u0084\\u0086-\\u009F]+")
private val INLINE_LINE_BREAKS = Regex("[\\r\\n\\u000B\\u000C\\u0085\\u2028\\u2029]")
private val INLINE_FORMAT_CHARS = Regex("[*_~`]+")
private val CURLY_APOSTROPHES = Regex("[\u2018\u2019\u00B4`]")
private val INLINE_WHITESPACE = Regex("\\s+")
private val PT_BR_LOCALE: Locale = Locale.forLanguageTag("pt-BR")

internal fun hasNameLetterAndNoDigit(text: String): Boolean {
    var hasLetter = false
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        if (Character.isDigit(cp)) return false
        if (Character.isLetter(cp)) hasLetter = true
        i += Character.charCount(cp)
    }
    return hasLetter
}

internal fun isValidNameWord(word: String): Boolean {
    var hasLetter = false
    var i = 0
    while (i < word.length) {
        val cp = Character.codePointAt(word, i)
        val isLetter = Character.isLetter(cp)
        val isMark = Character.getType(cp) == Character.NON_SPACING_MARK.toInt()
        if (!isLetter && !isMark && cp != '-'.code && cp != '\''.code) return false
        if (isLetter) hasLetter = true
        i += Character.charCount(cp)
    }
    return hasLetter
}

internal fun trimStartToFirstLetter(text: String): String {
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        if (Character.isLetter(cp)) return text.substring(i)
        i += Character.charCount(cp)
    }
    return ""
}

internal fun capitalizeFirstCodePoint(word: String, locale: Locale): String {
    if (word.isEmpty()) return word
    val cp = Character.codePointAt(word, 0)
    val count = Character.charCount(cp)
    val first = word.substring(0, count)
    val rest = word.substring(count)
    val head = if (count == 1) {
        val ch = word[0]
        if (ch.isLowerCase()) ch.titlecase(locale) else first
    } else {
        val titled = Character.toTitleCase(cp)
        if (titled != cp) StringBuilder(count).appendCodePoint(titled).toString() else first
    }
    return head + rest
}

/**
 * Extracts and capitalizes the customer's first name for natural WhatsApp greetings.
 * Returns null for blank text, phone-like strings, technical IDs or non-name tokens.
 */
internal fun extractFirstName(raw: String): String? {
    if (raw.any { it == '\n' || it == '\r' || it.code < 32 }) return null
    val cleaned = Normalizer.normalize(stripIgnoredNameProbeCodePoints(raw), Normalizer.Form.NFC)
        .replace(CURLY_APOSTROPHES, "'")
        .replace(SEARCH_WHITESPACE, " ")
        .trimUnicodeSpaces()
    if (cleaned.isEmpty()) return null
    if (cleaned.startsWith("wa:", ignoreCase = true)) return null
    if (PHONE_DIGIT_RUN.containsMatchIn(cleaned)) return null
    // Mantém a regra de BotCommunicationPolishTest: emoji/símbolo na frente não é pulado (rejeita "😀 Carlos").
    val first = cleaned.substringBefore(' ').trim { it == '-' || it == '\'' }
    if (first.codePointCount(0, first.length) !in 2..40) return null
    if (!isValidNameWord(first)) return null
    return capitalizeFirstCodePoint(first.lowercase(PT_BR_LOCALE), PT_BR_LOCALE)
}

private fun cleanInline(value: String): String =
    value
        .replace(INVISIBLE_MARKS, "")
        .replace(INLINE_CONTROL_CHARS, "")
        .replace(INLINE_FORMAT_CHARS, "")
        .replace(INLINE_LINE_BREAKS, " ")
        .replace(INLINE_WHITESPACE, " ")
        .trim()

/** Remove formatação/invisíveis (preservando ZWJ e NBSP), quebras de linha e excesso de espaços de valores dinâmicos. */
internal fun sanitizeInlineTemplateValue(raw: String, fallback: String = ""): String =
    cleanInline(raw).ifEmpty { cleanInline(fallback) }

private fun isStrippedPixKeyCodePoint(cp: Int): Boolean =
    cp in 0x0000..0x001F ||
        cp in 0x007F..0x009F ||
        cp == 0x00AD ||
        cp == 0x034F ||
        cp == 0x061C ||
        cp in 0x115F..0x1160 ||
        cp in 0x17B4..0x17B5 ||
        cp == 0x180E ||
        cp in 0x200B..0x200F ||
        cp in 0x2028..0x2029 ||
        cp in 0x202A..0x202E ||
        cp in 0x2060..0x2069 ||
        cp == 0x2800 ||
        cp == 0x3164 ||
        cp in 0xD800..0xDFFF ||
        cp in 0xFE00..0xFE0F ||
        cp == 0xFEFF ||
        cp == 0xFFA0 ||
        Character.getType(cp) == Character.FORMAT.toInt()

private fun isPixKeyEdgeWhitespace(ch: Char): Boolean =
    ch.isWhitespace() || Character.isSpaceChar(ch)

/**
 * Remove controles C0/C1/DEL, quebras de linha/tab, marcas/isolates bidi, fillers invisíveis,
 * Unicode Tags / `Cf` suplementares e surrogates desemparelhados da chave Pix antes de inseri-la em
 * mensagens ao cliente, preservando integralmente caracteres válidos de e-mail
 * (`_`, `*`, `~`, `` ` ``, `+`, `.`, `-`, `@`), telefone, CPF, CNPJ e EVP.
 */
internal fun sanitizePixKeyForMessage(raw: String): String {
    var firstBad = -1
    var firstBadLen = 0
    var i = 0
    while (i < raw.length) {
        val cp = Character.codePointAt(raw, i)
        val charCount = Character.charCount(cp)
        if (isStrippedPixKeyCodePoint(cp)) {
            firstBad = i
            firstBadLen = charCount
            break
        }
        i += charCount
    }
    val cleaned = if (firstBad < 0) {
        raw
    } else {
        buildString(raw.length - firstBadLen) {
            append(raw, 0, firstBad)
            var j = firstBad + firstBadLen
            while (j < raw.length) {
                val cp = Character.codePointAt(raw, j)
                val charCount = Character.charCount(cp)
                if (!isStrippedPixKeyCodePoint(cp)) {
                    append(raw, j, j + charCount)
                }
                j += charCount
            }
        }
    }
    return cleaned.trim(::isPixKeyEdgeWhitespace)
}

/** Neutraliza `*` em nomes dinâmicos antes de envolver em `*...*` no WhatsApp. */
internal fun whatsappBold(raw: String, fallback: String = ""): String {
    val clean = sanitizeInlineTemplateValue(raw, fallback)
    return if (clean.isEmpty()) "" else "*$clean*"
}

/** Prefixa `*<nome>*\n` na saudação quando o nome do salão está preenchido; vazio mantém o texto intacto. */
internal fun prependBusinessName(greeting: String, businessName: String): String {
    val normalized = normalizeBusinessName(businessName)
    if (normalized.isEmpty()) return greeting
    return if (greeting.isEmpty()) "*$normalized*" else "*$normalized*\n$greeting"
}

/** Formats inside the same transaction as the reservation and its immutable outbox entry. */
class ConversationReplyFormatter(private val db: AppDatabase) {
    suspend fun format(transition: Transition, clientId: String, preferences: ConversationPreferencesEntity): String {
        val key = transition.messageKey
        if (key == null || MessageTemplates.definitions.none { it.key == key }) return transition.reply
        val session = transition.session
        val target = session.targetAppointmentId?.let { db.dao().appointment(it) }
        val zone = resolveStoreTimeZone(db.dao().settingsValue()?.timezone)
        val targetTime = target?.let { Instant.ofEpochMilli(it.startsAtEpochMs).atZone(zone) }
        val localDate = session.date?.let {
            try { LocalDate.parse(it) }
            catch (_: java.time.DateTimeException) { null }
        } ?: targetTime?.toLocalDate()
        val date = localDate?.format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
        val confirmedClient = db.dao().client(clientId)?.takeIf { it.nameConfirmed }?.name
        val firstName = confirmedClient?.let(::extractFirstName)
        val values = buildMap {
            confirmedClient?.let {
                sanitizeInlineTemplateValue(it).takeIf(String::isNotEmpty)?.let { clean -> put("client", clean) }
            }
            firstName?.let { put("name", it) }
            val service = db.dao().service(session.service ?: target?.serviceId.orEmpty())
            service?.name?.let {
                put("service", truncateWithEllipsis(sanitizeInlineTemplateValue(it, "Serviço"), PersistentConversationCoordinator.MAX_CATALOG_NAME_DISPLAY_LENGTH))
            }
            val effectivePrice = if (target != null) effectivePriceCents(target, service) else service?.priceCents ?: 0L
            formatServicePrice(effectivePrice)?.let { put("price", it) }
            if (session.professional == "qualquer") put("professional", "qualquer profissional disponível")
            else db.dao().professional(session.professional ?: target?.professionalId.orEmpty())?.name?.let {
                put("professional", truncateWithEllipsis(sanitizeInlineTemplateValue(it, "Profissional"), PersistentConversationCoordinator.MAX_CATALOG_NAME_DISPLAY_LENGTH))
            }
            date?.let { put("date", it) }
            val time = session.time ?: targetTime?.format(DateTimeFormatter.ofPattern("HH:mm"))
            time?.let { put("time", it) }
            service?.let { formatServiceDuration(it.durationMinutes, time, zone = zone, date = localDate) }?.let { put("duration", it) }
        }
        val defaults = ConversationPreferencesEntity()
        val styleBody = ConversationStyles.body(
            key = key,
            presetId = preferences.stylePresetId,
            emojis = preferences.styleEmojis,
            formal = preferences.styleFormal,
            concise = preferences.styleConcise,
            withClientName = firstName != null,
        )
        val renderedIntro = MessageTemplates.render(key, overrideBody = null, values = values, fallback = null, styleBody = styleBody)
        val intro = if (key == "greeting") prependBusinessName(renderedIntro, businessNameOf(preferences.frameTitle)) else renderedIntro
        val instructions = when (key) {
            "greeting", "expired" -> transition.reply.removePrefix(defaults.greeting).trimStart()
            "invalid" -> transition.reply.removePrefix(defaults.invalidInput).trimStart()
            // Só números: o intro de `complete_menus` nunca manda digitar nada; o que sobra é a opção "0️⃣ Menu principal".
            "complete_menus" -> transition.reply.removePrefix("Esta ação já foi concluída.").trimStart()
            "complete" -> if (intro.contains("*menu*", ignoreCase = true)) {
                ""
            } else {
                transition.reply.removePrefix("Esta ação já foi concluída.").trimStart()
            }
            else -> transition.reply
        }
        // Cancellation places the factual summary before the next-step CTA; rescheduling already renders all fields once in rescheduled_details.
        val summary = if (key == "cancelled" && values.keys.containsAll(setOf("service", "professional", "date", "time"))) {
            "${whatsappBold(values.getValue("service"), "Serviço")} com ${whatsappBold(values.getValue("professional"), "Profissional")}, ${values.getValue("date")} às ${values.getValue("time")}."
        } else ""
        return if (key == "cancelled") {
            joinBlocks(intro, summary, instructions)
        } else {
            joinBlocks(intro, instructions, summary)
        }
    }
}
