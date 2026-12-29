package com.barberflow.app.barbearia

import com.barberflow.app.contatos.isIgnoredNameProbeCodePoint
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.messaging.safeTake
import java.text.Collator
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private val CLIENT_LOCALE_PT_BR: Locale = Locale.forLanguageTag("pt-BR")
private val COMBINING_DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")
internal val SEARCH_WHITESPACE = Regex("[\\s\\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+")
private val SHORT_MONTHS_PT_BR = listOf(
    "jan", "fev", "mar", "abr", "mai", "jun",
    "jul", "ago", "set", "out", "nov", "dez",
)
private val CLIENT_SHORT_WEEKDAYS_PT_BR = listOf("Seg", "Ter", "Qua", "Qui", "Sex", "Sáb", "Dom")
private val CLIENT_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private const val STATUS_CONFIRMED = "CONFIRMED"
private const val SHORT_STATUS_WEEKDAY_MAX_DAYS = 6L

internal data class ClientStatusLabel(
    val text: String,
    val isToday: Boolean,
)

internal val EMPTY_CLIENT_STATUS = ClientStatusLabel(
    text = "",
    isToday = false,
)

/** Tinge o avatar do cliente somente quando há status de próximo horário visível à direita. */
internal fun shouldTintClientAvatar(status: ClientStatusLabel): Boolean = status.text.isNotEmpty()

internal data class ClientVisitSummary(
    val text: String,
    val hasUpcoming: Boolean,
    val isTodayUpcoming: Boolean,
)

internal val NEW_CLIENT_SUMMARY = ClientVisitSummary(
    text = "Novo cliente",
    hasUpcoming = false,
    isTodayUpcoming = false,
)

/** Remove marcas invisíveis, controles, acentos, espaços extras e diferenças de maiúsculas para busca em pt-BR. */
internal fun normalizeSearchText(value: String): String {
    val cleaned = stripControlAndInvisibleMarks(value, preserveZwj = true)
    val collapsed = SEARCH_WHITESPACE.replace(cleaned, " ").trim()
    val decomposed = Normalizer.normalize(collapsed, Normalizer.Form.NFD)
    val stripped = COMBINING_DIACRITICS.replace(decomposed, "")
    return SEARCH_WHITESPACE.replace(stripped, " ").trim().lowercase(CLIENT_LOCALE_PT_BR)
}

private fun isInvisibleFormatMark(ch: Char, preserveZwj: Boolean): Boolean =
    ch == '\u00AD' ||
        ch == '\u061C' ||
        ch == '\u200B' ||
        ch == '\u200C' ||
        (!preserveZwj && ch == '\u200D') ||
        ch == '\u200E' ||
        ch == '\u200F' ||
        ch in '\u202A'..'\u202E' ||
        ch == '\u2060' ||
        ch == '\u2063' ||
        ch in '\u2066'..'\u2069' ||
        ch == '\uFEFF'

/**
 * Remove marcas invisíveis e controles bidi (`\u00AD`, `\u061C`, `\u200B-\u200F`, `\u202A-\u202E`,
 * `\u2060`, `\u2063`, `\u2066-\u2069`, `\uFEFF`). Por padrão remove também ZWJ (`\u200D`, adequado
 * para telefones); passe [preserveZwj] = true para preservar emojis compostos em nomes.
 */
internal fun stripInvisibleFormatMarks(raw: String, preserveZwj: Boolean = false): String {
    var firstBad = -1
    for (i in 0 until raw.length) {
        if (isInvisibleFormatMark(raw[i], preserveZwj)) {
            firstBad = i
            break
        }
    }
    if (firstBad < 0) return raw
    return buildString(raw.length - 1) {
        append(raw, 0, firstBad)
        for (i in firstBad + 1 until raw.length) {
            val ch = raw[i]
            if (!isInvisibleFormatMark(ch, preserveZwj)) append(ch)
        }
    }
}

private fun isPhoneDisallowedCodePoint(cp: Int): Boolean =
    cp == 0x2028 ||
        cp == 0x2029 ||
        Character.isISOControl(cp) ||
        isIgnoredNameProbeCodePoint(cp)

/**
 * Reconhece espaços ASCII e Unicode (`\u0085`, `\u00A0`, `\u1680`, `\u2000-\u200A`,
 * `\u2028`, `\u2029`, `\u202F`, `\u205F`, `\u3000` e demais espaços `Char.isWhitespace()`/`isSpaceChar()`).
 */
internal fun isUnicodeSpace(ch: Char): Boolean =
    ch.isWhitespace() || Character.isSpaceChar(ch) || ch == '\u0085'

/** Remove espaços ASCII e Unicode das pontas da string. */
internal fun String.trimUnicodeSpaces(): String = trim(::isUnicodeSpace)

private fun isPhoneWhitespace(ch: Char): Boolean =
    ch.isWhitespace() || Character.isSpaceChar(ch)

/**
 * Remove marcas invisíveis/bidi/formato Unicode (`Cf`, incluindo ZWJ, `\u2061..\u2064` e tags
 * suplementares `U+E0001..U+E007F`), seletores de variação (`U+FE00..U+FE0F`, `U+E0100..U+E01EF`),
 * `U+20E3`, fillers (`U+034F`, `U+115F..U+1160`, `U+17B4..U+17B5`, `U+180E`, `U+2800`, `U+3164`,
 * `U+FFA0`), controles C0/DEL/C1, separadores `\u2028`/`\u2029` e surrogates soltos de textos de
 * telefone, preservando pares substitutos válidos.
 */
internal fun stripPhoneInvisibleAndControls(raw: String): String {
    var firstBad = -1
    var firstBadCount = 0
    var i = 0
    while (i < raw.length) {
        val cp = Character.codePointAt(raw, i)
        val count = Character.charCount(cp)
        if (isPhoneDisallowedCodePoint(cp)) {
            firstBad = i
            firstBadCount = count
            break
        }
        i += count
    }
    if (firstBad < 0) return raw
    return buildString(raw.length - firstBadCount) {
        append(raw, 0, firstBad)
        var j = firstBad + firstBadCount
        while (j < raw.length) {
            val cp = Character.codePointAt(raw, j)
            val count = Character.charCount(cp)
            if (!isPhoneDisallowedCodePoint(cp)) {
                append(raw, j, j + count)
            }
            j += count
        }
    }
}

/** Mantém apenas dígitos ASCII (0-9). */
internal fun digitsOnly(value: String): String = buildString(value.length) {
    for (ch in value) {
        if (ch in '0'..'9') append(ch)
    }
}

internal const val MAX_PHONE_LENGTH = 64
internal const val MIN_PHONE_DIGITS = 8
internal const val MAX_PHONE_DIGITS = 15
private const val BRAZIL_COMPLETE_PHONE_DIGITS = 10
private const val MAX_DISPLAY_PHONE_LENGTH = 256

/** Limita o telefone ao mesmo teto da restauração de cópia (64 chars), removendo marcas invisíveis/bidi e controles C0/DEL/C1 sem partir par substituto (emoji). */
internal fun limitClientPhone(raw: String, maxChars: Int = MAX_PHONE_LENGTH): String =
    safeTake(stripPhoneInvisibleAndControls(raw), maxChars)

private fun hasUnicodeLetter(value: String): Boolean {
    var i = 0
    while (i < value.length) {
        val cp = Character.codePointAt(value, i)
        if (Character.isLetter(cp)) return true
        i += Character.charCount(cp)
    }
    return false
}

/**
 * Valida o telefone do cliente: vazio continua permitido; se preenchido, respeita [MAX_PHONE_LENGTH]
 * no texto total, não aceita letras e exige de 8 a 15 dígitos (0-9) antes do primeiro `,`, `;`, `#` ou `*`.
 * Quando começa explicitamente com `+55` ou `0055`, exige DDD brasileiro (12–13 dígitos contando o
 * `55`, ou 13–14 dígitos com `0` antes do DDD; mais o prefixo `00` quando for `0055`).
 */
internal fun isValidClientPhone(raw: String): Boolean {
    val rawTrimmed = raw.trim(::isPhoneWhitespace)
    if (rawTrimmed.isEmpty()) return true
    if (rawTrimmed.length > MAX_PHONE_LENGTH) return false
    val trimmed = stripPhoneInvisibleAndControls(rawTrimmed).trim(::isPhoneWhitespace)
    if (trimmed.isEmpty()) return false
    if (hasUnicodeLetter(trimmed)) return false
    val main = trimForComparison(trimmed)
    val mainDigits = digitsOnly(main)
    if (startsWithExplicitBrazilDdi(main, mainDigits)) {
        return hasValidExplicitBrazilDdiDigits(mainDigits)
    }
    if (startsWithDoubleZeroBrazilDdi(main, mainDigits)) {
        return hasValidDoubleZeroBrazilDdiDigits(mainDigits)
    }
    return mainDigits.length in MIN_PHONE_DIGITS..MAX_PHONE_DIGITS
}

/** Texto de erro do campo Telefone: com +55 ou 0055, distingue falta de DDD e excesso de dígitos do erro geral. */
internal fun clientPhoneErrorText(raw: String): String {
    val rawTrimmed = raw.trim(::isPhoneWhitespace)
    val trimmed = stripPhoneInvisibleAndControls(rawTrimmed).trim(::isPhoneWhitespace)
    val main = trimForComparison(trimmed)
    val mainDigits = digitsOnly(main)
    val semErroDeTexto = rawTrimmed.length <= MAX_PHONE_LENGTH && !hasUnicodeLetter(trimmed)
    return when {
        semErroDeTexto && startsWithExplicitBrazilDdi(main, mainDigits) && hasExplicitBrazilDdiExcessDigits(mainDigits.drop(2)) ->
            "Com +55, há dígitos a mais: por exemplo +55 34 99999-9999."
        semErroDeTexto && startsWithDoubleZeroBrazilDdi(main, mainDigits) && hasExplicitBrazilDdiExcessDigits(mainDigits.drop(4)) ->
            "Com 0055, há dígitos a mais: por exemplo 0055 34 99999-9999."
        semErroDeTexto && startsWithExplicitBrazilDdi(main, mainDigits) && !hasValidExplicitBrazilDdiDigits(mainDigits) ->
            "Com +55, coloque o DDD: por exemplo +55 34 99999-9999."
        semErroDeTexto && startsWithDoubleZeroBrazilDdi(main, mainDigits) && !hasValidDoubleZeroBrazilDdiDigits(mainDigits) ->
            "Com 0055, coloque o DDD: por exemplo 0055 34 99999-9999."
        else -> "Informe de 8 a 15 dígitos, sem letras, ou deixe em branco."
    }
}

/** Remove o DDI brasileiro `55` quando o número tem 12 ou 13 dígitos começando com `55` seguido de DDD válido (ou `550` + DDD válido em 13 dígitos), mesma regra de [formatPhone]. */
internal fun stripBrazilDdi(digits: String): String = when {
    (digits.length == 12 || digits.length == 13) &&
        digits.startsWith("55") &&
        (isBrazilianDdd(digits, startIndex = 2) || (digits.length == 13 && digits.startsWith("550") && isBrazilianDdd(digits, startIndex = 3))) ->
        digits.drop(2)
    else -> digits
}

/** Extrai apenas os dígitos ASCII do telefone, removendo o DDI brasileiro `55` quando aplicável. */
internal fun normalizedPhoneDigits(raw: String): String = stripBrazilDdi(digitsOnly(raw))

private fun isBrazilianDdd(digits: String, startIndex: Int = 0): Boolean =
    digits.length >= startIndex + 2 &&
        digits[startIndex] in '1'..'9' &&
        digits[startIndex + 1] in '1'..'9'

private fun isBrazilianMobileStart(ch: Char): Boolean = ch in '6'..'9'

private fun isDoubleZeroInternational(trimmed: String, digits: String): Boolean =
    trimmed.startsWith("00") && digits.length >= 10 && digits[2] != '0'

private fun isDoubleZeroInternationalQuery(trimmed: String, digits: String): Boolean =
    trimmed.startsWith("00") &&
        digits.length >= 3 &&
        digits[2] != '0' &&
        digits != "005" &&
        !digits.startsWith("0055")

private fun isForeignPhone(trimmed: String, digits: String): Boolean {
    val clean = stripPhoneInvisibleAndControls(trimmed).trim(::isPhoneWhitespace)
    return (clean.startsWith("+") && !digits.startsWith("55")) ||
        (isDoubleZeroInternational(clean, digits) && !digits.startsWith("0055"))
}

private fun foreignDigitsForComparison(trimmed: String, digits: String): String =
    if (isDoubleZeroInternational(trimmed, digits)) digits.drop(2) else digits

private fun startsWithExplicitBrazilDdi(trimmed: String, digits: String): Boolean =
    trimmed.startsWith("+") && digits.startsWith("55")

private fun startsWithDoubleZeroBrazilDdi(trimmed: String, digits: String): Boolean =
    trimmed.startsWith("00") && digits.startsWith("0055")

/**
 * Com `0055` explícito o DDD é obrigatório (mesma regra de [hasValidExplicitBrazilDdiDigits] após o `00`).
 */
private fun hasValidDoubleZeroBrazilDdiDigits(digits: String): Boolean =
    digits.startsWith("0055") && hasValidExplicitBrazilDdiDigits(digits.drop(2))

/**
 * Tamanho em dígitos do prefixo explícito de DDI brasileiro (`2` para `+55`, `4` para `0055`,
 * `0` quando ausente). Usado apenas em buscas por dígitos para suportar consultas parciais com
 * `0055` sem alterar validação nem [phoneComparisonKey].
 */
private fun explicitBrazilDdiLength(trimmed: String, digits: String): Int = when {
    startsWithExplicitBrazilDdi(trimmed, digits) -> 2
    startsWithDoubleZeroBrazilDdi(trimmed, digits) -> 4
    else -> 0
}

/**
 * Com `+55` explícito o DDD é obrigatório (12–13 dígitos contando o `55`, ou 13–14 dígitos com
 * `0` de tronco antes do DDD), evitando ler o DDI `55` como DDD 55.
 */
private fun hasValidExplicitBrazilDdiDigits(digits: String): Boolean = when {
    !digits.startsWith("55") -> false
    digits.length in 12..13 && isBrazilianDdd(digits, startIndex = 2) -> true
    digits.length in 13..14 && digits.startsWith("550") && isBrazilianDdd(digits, startIndex = 3) -> true
    else -> false
}

private fun hasExplicitBrazilDdiExcessDigits(digitsAfter55: String): Boolean = when {
    digitsAfter55.startsWith("0") ->
        digitsAfter55.length > 12 && isBrazilianDdd(digitsAfter55, startIndex = 1)
    else ->
        digitsAfter55.length > 11 && isBrazilianDdd(digitsAfter55, startIndex = 0)
}

private fun stripComparisonBrazilDdi(
    trimmed: String,
    digits: String,
    stripExplicitPlus55: Boolean,
): String = when {
    stripExplicitPlus55 && startsWithExplicitBrazilDdi(trimmed, digits) -> digits.drop(2)
    (digits.length == 12 || digits.length == 13) &&
        digits.startsWith("55") &&
        (isBrazilianDdd(digits, startIndex = 2) || (digits.length == 13 && digits.startsWith("550") && isBrazilianDdd(digits, startIndex = 3))) ->
        digits.drop(2)
    digits.length == 14 && digits.startsWith("550") && isBrazilianDdd(digits, startIndex = 3) -> digits.drop(2)
    (digits.length == 14 || digits.length == 15) && digits.startsWith("0055") && isBrazilianDdd(digits, startIndex = 4) -> digits.drop(4)
    (digits.length == 15 || digits.length == 16) && digits.startsWith("00550") && isBrazilianDdd(digits, startIndex = 5) -> digits.drop(4)
    else -> digits
}

/**
 * Remove `0` + código de operadora de 2 dígitos (`[1-9][0-9]`) quando o que sobra é um número
 * brasileiro completo (DDD válido + 8 ou 9 dígitos). Nunca toca `00...` (DDI internacional),
 * `0800...` nem números curtos ou sem DDD.
 */
private fun stripComparisonCarrierCode(digits: String): String =
    if ((digits.length == 13 || digits.length == 14) &&
        digits.startsWith("0") &&
        digits[1] in '1'..'9' &&
        isBrazilianDdd(digits, startIndex = 3)
    ) {
        digits.drop(3)
    } else {
        digits
    }

private fun stripComparisonTrunkZero(digits: String, allowPartialPrefix: Boolean): String {
    if (!digits.startsWith("0")) return digits
    val validLength = if (allowPartialPrefix) {
        digits.length in 3..12
    } else {
        digits.length == 11 || digits.length == 12
    }
    return if (validLength && isBrazilianDdd(digits, startIndex = 1)) {
        digits.drop(1)
    } else {
        digits
    }
}

private fun normalizeBrazilianMobileNinthDigit(digits: String): String = when {
    digits.length == 10 && isBrazilianDdd(digits) && isBrazilianMobileStart(digits[2]) ->
        digits.substring(0, 2) + "9" + digits.substring(2)
    digits.length == 8 && isBrazilianMobileStart(digits[0]) ->
        "9" + digits
    else -> digits
}

private fun stripMobileNinthDigitForSearch(canonicalPhoneKey: String): String? =
    if (canonicalPhoneKey.length == 11 &&
        isBrazilianDdd(canonicalPhoneKey) &&
        canonicalPhoneKey[2] == '9' &&
        isBrazilianMobileStart(canonicalPhoneKey[3])
    ) {
        canonicalPhoneKey.substring(0, 2) + canonicalPhoneKey.substring(3)
    } else {
        null
    }

private fun hasBrazilianDddAndSubscriber(key: String): Boolean =
    (key.length == 10 || key.length == 11) && isBrazilianDdd(key)

private fun isBrazilianSubscriberOnly(key: String): Boolean =
    key.length == 8 || key.length == 9

private fun brazilianKeysMatchWithOptionalDdd(first: String, second: String): Boolean {
    if (first == second) return true
    return when {
        hasBrazilianDddAndSubscriber(first) && isBrazilianSubscriberOnly(second) ->
            first.substring(2) == second
        hasBrazilianDddAndSubscriber(second) && isBrazilianSubscriberOnly(first) ->
            second.substring(2) == first
        else -> false
    }
}

/** Remove marcas invisíveis/bidi, controles C0/DEL/C1 e pausa/ramal a partir da primeira vírgula, ponto e vírgula, cerquilha ou asterisco, só para comparação/busca/validação. */
private fun trimForComparison(raw: String): String {
    val clean = stripPhoneInvisibleAndControls(raw)
    val cut = clean.indexOfFirst { it == ',' || it == ';' || it == '#' || it == '*' }
    return (if (cut >= 0) clean.substring(0, cut) else clean).trim(::isPhoneWhitespace)
}

/**
 * Chave de comparação de telefone usada apenas para aviso de duplicidade e busca na tela
 * (não altera o texto salvo no banco nem [normalizedPhoneDigits]).
 *
 * Corta pausa/ramal no primeiro `,`, `;`, `#` ou `*` antes de extrair dígitos. Mantém `digits` para estrangeiros
 * (incluindo `00...` não brasileiro, preservando os dígitos esperados pelos chamadores e testes; a equivalência
 * `00` ↔ `+` acontece em [phonesMatchForComparison] e [phoneMatchesDigitQuery]). Para números brasileiros:
 * remove DDI `55` (12–13 dígitos, 14 dígitos com `550` + DDD, `0055` seguido de DDD válido +
 * 8 ou 9 dígitos — com ou sem zero de tronco — ou busca começando com `+55` quando
 * [stripExplicitPlus55] é verdadeiro), remove `0` + operadora de 2 dígitos quando sobra um
 * número brasileiro completo (DDD válido + 8 ou 9 dígitos), remove o zero de tronco antes do
 * DDD e trata celular de 8 dígitos começando em `6..9` como equivalente a `9` + 8 dígitos.
 */
internal fun phoneComparisonKey(raw: String, stripExplicitPlus55: Boolean = false): String {
    val trimmed = trimForComparison(raw)
    val digits = digitsOnly(trimmed)
    if (digits.isEmpty()) return ""
    if (isForeignPhone(trimmed, digits)) return digits
    if (!stripExplicitPlus55 && startsWithExplicitBrazilDdi(trimmed, digits) && !hasValidExplicitBrazilDdiDigits(digits)) {
        return ""
    }

    val withoutDdi = stripComparisonBrazilDdi(trimmed, digits, stripExplicitPlus55)
    val withoutCarrier = stripComparisonCarrierCode(withoutDdi)
    val withoutTrunkZero = stripComparisonTrunkZero(withoutCarrier, allowPartialPrefix = stripExplicitPlus55)
    return normalizeBrazilianMobileNinthDigit(withoutTrunkZero)
}

/**
 * Indica se [raw] identifica o telefone de forma completa (não apenas um assinante local sem DDD):
 * - estrangeiro (`+` não-BR ou `00` não-BR): pelo menos [MIN_PHONE_DIGITS] (8) dígitos úteis após remover `00`,
 *   cobrindo números internacionais curtos válidos (ex.: `+376 123 456` / `00376 123 456` e `+1 555 1234` / `001 555 1234`);
 * - nacional: [phoneComparisonKey] com pelo menos [BRAZIL_COMPLETE_PHONE_DIGITS] (10) dígitos (DDD + assinante),
 *   exigindo DDD válido quando começa com `0055`.
 */
internal fun hasCompletePhoneKey(raw: String): Boolean {
    val trimmed = trimForComparison(raw)
    val digits = digitsOnly(trimmed)
    if (digits.isEmpty()) return false
    return if (isForeignPhone(trimmed, digits)) {
        foreignDigitsForComparison(trimmed, digits).length >= MIN_PHONE_DIGITS
    } else {
        if (startsWithDoubleZeroBrazilDdi(trimmed, digits) && !hasValidDoubleZeroBrazilDdiDigits(digits)) {
            return false
        }
        phoneComparisonKey(trimmed).length >= BRAZIL_COMPLETE_PHONE_DIGITS
    }
}

/**
 * Compara dois telefones completos para aviso de duplicidade na tela, ignorando máscara, pausa/ramal
 * após `,`, `;`, `#` ou `*`, DDI 55, zero de tronco e ausência do 9º dígito em celulares, além de comparar
 * número sem DDD (8–9 dígitos) com o final de um número brasileiro com DDD.
 */
internal fun phonesMatchForComparison(firstPhone: String, secondPhone: String): Boolean {
    val firstTrimmed = trimForComparison(firstPhone)
    val secondTrimmed = trimForComparison(secondPhone)
    val firstDigits = digitsOnly(firstTrimmed)
    val secondDigits = digitsOnly(secondTrimmed)
    if (firstDigits.isEmpty() || secondDigits.isEmpty()) return false
    val firstForeign = isForeignPhone(firstTrimmed, firstDigits)
    val secondForeign = isForeignPhone(secondTrimmed, secondDigits)
    if (firstForeign || secondForeign) {
        return firstForeign == secondForeign &&
            foreignDigitsForComparison(firstTrimmed, firstDigits) == foreignDigitsForComparison(secondTrimmed, secondDigits)
    }
    val firstKey = phoneComparisonKey(firstTrimmed)
    val secondKey = phoneComparisonKey(secondTrimmed)
    if (firstKey.isEmpty() || secondKey.isEmpty()) return false
    return brazilianKeysMatchWithOptionalDdd(firstKey, secondKey)
}

internal class PhoneSearchKey(
    val rawDigits: String,
    val isForeign: Boolean,
    val foreignComparisonDigits: String,
    val phoneKey: String,
    val phoneWithoutNinth: String?,
    val legacyPlus55AfterDdi: String?,
    val explicitDdiLen: Int,
    val hasAnyBrazilDdi: Boolean,
)

/** Pré-computa as chaves numéricas de busca de um telefone ou rótulo para evitar recomputar a cada tecla. */
internal fun preparePhoneSearchKey(raw: String): PhoneSearchKey? {
    val trimmedPhone = trimForComparison(raw)
    val rawPhoneDigits = digitsOnly(trimmedPhone)
    if (rawPhoneDigits.isEmpty()) return null

    if (isForeignPhone(trimmedPhone, rawPhoneDigits)) {
        return PhoneSearchKey(
            rawDigits = rawPhoneDigits,
            isForeign = true,
            foreignComparisonDigits = foreignDigitsForComparison(trimmedPhone, rawPhoneDigits),
            phoneKey = "",
            phoneWithoutNinth = null,
            legacyPlus55AfterDdi = null,
            explicitDdiLen = 0,
            hasAnyBrazilDdi = false,
        )
    }

    val phoneKey = phoneComparisonKey(trimmedPhone)
    val explicitDdiLen = explicitBrazilDdiLength(trimmedPhone, rawPhoneDigits)
    if (phoneKey.isEmpty()) {
        val legacyPlus55AfterDdi = if (startsWithExplicitBrazilDdi(trimmedPhone, rawPhoneDigits)) {
            rawPhoneDigits.drop(2).takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return PhoneSearchKey(
            rawDigits = rawPhoneDigits,
            isForeign = false,
            foreignComparisonDigits = "",
            phoneKey = "",
            phoneWithoutNinth = null,
            legacyPlus55AfterDdi = legacyPlus55AfterDdi,
            explicitDdiLen = explicitDdiLen,
            hasAnyBrazilDdi = false,
        )
    }

    val hasAnyBrazilDdi = explicitDdiLen > 0 ||
        stripComparisonBrazilDdi(trimmedPhone, rawPhoneDigits, stripExplicitPlus55 = false) != rawPhoneDigits
    return PhoneSearchKey(
        rawDigits = rawPhoneDigits,
        isForeign = false,
        foreignComparisonDigits = "",
        phoneKey = phoneKey,
        phoneWithoutNinth = stripMobileNinthDigitForSearch(phoneKey),
        legacyPlus55AfterDdi = null,
        explicitDdiLen = explicitDdiLen,
        hasAnyBrazilDdi = hasAnyBrazilDdi,
    )
}

internal class PhoneDigitQuery private constructor(
    private val rawQueryDigits: String,
    private val queryStartsWithPlus: Boolean,
    private val queryForeign: Boolean,
    private val queryPartialDoubleZero: Boolean,
    private val normalizedForeignQuery: String,
    private val queryDdiLength: Int,
    private val queryAfterDdi: String,
    private val localPrefix: String,
    private val normalizedLocal: String,
    private val withoutTrunkZero: String,
    private val hasNormalizedPrefix: Boolean,
    private val queryKey: String,
) {
    fun matches(target: PhoneSearchKey): Boolean {
        if (target.isForeign || queryForeign) {
            if (target.isForeign && (queryForeign || queryPartialDoubleZero)) {
                return target.foreignComparisonDigits.contains(normalizedForeignQuery)
            }
            if (target.isForeign && !queryStartsWithPlus) {
                return target.rawDigits.contains(rawQueryDigits)
            }
            return false
        }

        if (target.phoneKey.isEmpty()) {
            val phoneAfterDdi = target.legacyPlus55AfterDdi ?: return false
            if (queryDdiLength > 0) {
                return queryAfterDdi.isEmpty() || phoneAfterDdi.startsWith(queryAfterDdi)
            }
            return !queryStartsWithPlus && phoneAfterDdi.contains(rawQueryDigits)
        }

        if (queryDdiLength > 0) {
            if (queryAfterDdi.isEmpty()) return target.hasAnyBrazilDdi
            if (queryDdiLength == 4 && target.explicitDdiLen == 4 && target.rawDigits.startsWith(rawQueryDigits)) {
                return true
            }
            if (localPrefix.isEmpty()) return false
            if (target.phoneKey.startsWith(localPrefix) || target.phoneKey.startsWith(normalizedLocal)) return true
            if (target.phoneWithoutNinth != null && target.phoneWithoutNinth.startsWith(localPrefix)) return true
            return queryDdiLength == 2 && brazilianKeysMatchWithOptionalDdd(target.phoneKey, normalizedLocal)
        }

        if (target.rawDigits.contains(rawQueryDigits)) return true
        if (target.phoneKey.contains(rawQueryDigits)) return true

        if (hasNormalizedPrefix) {
            if (withoutTrunkZero.isEmpty()) return false
            if (target.phoneKey.startsWith(withoutTrunkZero) || target.phoneKey.startsWith(queryKey)) return true
            if (target.phoneWithoutNinth != null && target.phoneWithoutNinth.startsWith(withoutTrunkZero)) return true
            return brazilianKeysMatchWithOptionalDdd(target.phoneKey, queryKey)
        }

        if (target.phoneKey.contains(queryKey)) return true
        if (target.phoneWithoutNinth != null && target.phoneWithoutNinth.startsWith(rawQueryDigits)) return true
        return brazilianKeysMatchWithOptionalDdd(target.phoneKey, queryKey)
    }

    companion object {
        fun prepare(queryDigits: String): PhoneDigitQuery? {
            val trimmedQuery = trimForComparison(queryDigits)
            val rawQueryDigits = digitsOnly(trimmedQuery)
            if (rawQueryDigits.isEmpty()) return null

            val queryForeign = isForeignPhone(trimmedQuery, rawQueryDigits)
            val queryPartialDoubleZero = !queryForeign && isDoubleZeroInternationalQuery(trimmedQuery, rawQueryDigits)
            val normalizedForeignQuery = when {
                queryForeign -> foreignDigitsForComparison(trimmedQuery, rawQueryDigits)
                queryPartialDoubleZero -> rawQueryDigits.drop(2)
                else -> ""
            }
            val queryDdiLength = explicitBrazilDdiLength(trimmedQuery, rawQueryDigits)
            val queryAfterDdi = if (queryDdiLength > 0) rawQueryDigits.drop(queryDdiLength) else ""
            val localPrefix = if (queryDdiLength > 0 && queryAfterDdi.isNotEmpty()) {
                stripComparisonTrunkZero(queryAfterDdi, allowPartialPrefix = true)
            } else {
                ""
            }
            val normalizedLocal = if (localPrefix.isNotEmpty()) {
                normalizeBrazilianMobileNinthDigit(localPrefix)
            } else {
                ""
            }
            val withoutDdi = if (queryDdiLength == 0) {
                stripComparisonBrazilDdi(trimmedQuery, rawQueryDigits, stripExplicitPlus55 = false)
            } else {
                ""
            }
            val withoutCarrier = if (queryDdiLength == 0) stripComparisonCarrierCode(withoutDdi) else ""
            val withoutTrunkZero = if (queryDdiLength == 0) {
                stripComparisonTrunkZero(withoutCarrier, allowPartialPrefix = true)
            } else {
                ""
            }
            val hasNormalizedPrefix = queryDdiLength == 0 && (
                withoutDdi != rawQueryDigits ||
                    withoutCarrier != withoutDdi ||
                    withoutTrunkZero != withoutCarrier
                )
            val queryKey = if (queryDdiLength == 0) normalizeBrazilianMobileNinthDigit(withoutTrunkZero) else ""

            return PhoneDigitQuery(
                rawQueryDigits = rawQueryDigits,
                queryStartsWithPlus = trimmedQuery.startsWith("+"),
                queryForeign = queryForeign,
                queryPartialDoubleZero = queryPartialDoubleZero,
                normalizedForeignQuery = normalizedForeignQuery,
                queryDdiLength = queryDdiLength,
                queryAfterDdi = queryAfterDdi,
                localPrefix = localPrefix,
                normalizedLocal = normalizedLocal,
                withoutTrunkZero = withoutTrunkZero,
                hasNormalizedPrefix = hasNormalizedPrefix,
                queryKey = queryKey,
            )
        }
    }
}

/** Pré-computa a consulta numérica de telefone uma vez por busca antes de filtrar a lista. */
internal fun preparePhoneDigitQuery(queryDigits: String): PhoneDigitQuery? =
    PhoneDigitQuery.prepare(queryDigits)

/**
 * Compara dígitos do telefone com a busca de dígitos tratando pausa/ramal após `,`, `;`, `#` ou `*`, DDI
 * brasileiro `55` (inclusive busca parcial começando com `+55` ou `0055`), zero de tronco, celular
 * com/sem 9º dígito e número sem DDD.
 */
internal fun phoneMatchesDigitQuery(phone: String, queryDigits: String): Boolean {
    val query = preparePhoneDigitQuery(queryDigits) ?: return false
    val target = preparePhoneSearchKey(phone) ?: return false
    return query.matches(target)
}

/**
 * Procura outro cliente cadastrado com telefone equivalente (ignorando máscara, DDI 55, zero de
 * tronco, ausência do 9º dígito em celulares e comparando número sem DDD com o final do outro).
 * Telefone vazio não compara. Ao editar um cliente, informe [excludeClientId] e [originalPhone]
 * para comparar apenas quando o telefone foi alterado.
 */
internal fun findDuplicateClientByPhone(
    phone: String,
    clients: List<ClientEntity>,
    excludeClientId: String? = null,
    originalPhone: String? = null,
): ClientEntity? {
    if (phoneComparisonKey(phone).isEmpty()) return null
    if (excludeClientId != null && originalPhone != null && phonesMatchForComparison(originalPhone, phone)) {
        return null
    }
    return clients.firstOrNull { candidate ->
        candidate.id != excludeClientId &&
            phonesMatchForComparison(candidate.phone, phone)
    }
}

internal fun formatDuplicatePhoneWarning(clientName: String): String {
    val cleanName = stripControlAndInvisibleMarks(clientName, preserveZwj = true)
        .trimUnicodeSpaces()
    return "Já existe um cliente com esse telefone: $cleanName."
}

/** Ordena clientes em ordem alfabética pt-BR sem jogar minúsculas nem acentos para o fim da lista. */
internal fun sortClientsForDisplay(clients: List<ClientEntity>): List<ClientEntity> {
    if (clients.size <= 1) return clients
    val collator = Collator.getInstance(CLIENT_LOCALE_PT_BR).apply {
        strength = Collator.SECONDARY
        decomposition = Collator.CANONICAL_DECOMPOSITION
    }
    // A chave de ordenação é calculada uma vez por cliente: comparar os textos de novo a cada par pesava com milhares de cadastros.
    return clients
        .map { client ->
            val name = stripControlAndInvisibleMarks(client.name, preserveZwj = true)
                .trimUnicodeSpaces()
            Triple(collator.getCollationKey(name), name, client)
        }
        .sortedWith { a, b ->
            val byLocale = a.first.compareTo(b.first)
            if (byLocale != 0) return@sortedWith byLocale
            val byExactName = a.second.compareTo(b.second)
            if (byExactName != 0) return@sortedWith byExactName
            a.third.id.compareTo(b.third.id)
        }
        .map { it.third }
}

/**
 * Indica se [normalizedQuery] contém ao menos uma letra real, ignorando fillers (`\u115F`,
 * `\u1160`, `\u3164`, `\uFFA0`) e demais code points de [isIgnoredNameProbeCodePoint].
 */
internal fun hasSearchTextLetter(normalizedQuery: String): Boolean {
    var i = 0
    while (i < normalizedQuery.length) {
        val cp = Character.codePointAt(normalizedQuery, i)
        if (!isIgnoredNameProbeCodePoint(cp) && Character.isLetter(cp)) {
            return true
        }
        i += Character.charCount(cp)
    }
    return false
}

/** Filtra clientes por nome ou telefone sem diferenciar acento, maiúscula, máscara, DDI 55, zero de tronco ou 9º dígito. */
internal fun filterClients(clients: List<ClientEntity>, query: String): List<ClientEntity> {
    val normalizedQuery = normalizeSearchText(query)
    if (normalizedQuery.isEmpty()) return clients
    val trimmed = SEARCH_WHITESPACE.replace(query, " ").trim()
    val digitQuery = if (!hasSearchTextLetter(normalizedQuery)) {
        preparePhoneDigitQuery(trimmed)
    } else {
        null
    }
    return clients.filter { client ->
        normalizeSearchText(client.name).contains(normalizedQuery) ||
            normalizeSearchText(client.phone).contains(normalizedQuery) ||
            (digitQuery != null && preparePhoneSearchKey(client.phone)?.let(digitQuery::matches) == true)
    }
}

/**
 * Índice em memória para repetir buscas em [clients] sem renormalizar nomes e telefones a cada tecla.
 * Mantém paridade exata com [filterClients].
 */
internal class IndexedClientSearch private constructor(
    private val clients: List<ClientEntity>,
    private val entries: List<Entry>,
) {
    private class Entry(
        val client: ClientEntity,
        val normalizedName: String,
        val normalizedPhone: String,
        val phoneKey: PhoneSearchKey?,
    )

    fun filter(query: String): List<ClientEntity> {
        val normalizedQuery = normalizeSearchText(query)
        if (normalizedQuery.isEmpty()) return clients
        val trimmed = SEARCH_WHITESPACE.replace(query, " ").trim()
        val digitQuery = if (!hasSearchTextLetter(normalizedQuery)) {
            preparePhoneDigitQuery(trimmed)
        } else {
            null
        }
        val result = ArrayList<ClientEntity>()
        for (entry in entries) {
            if (entry.normalizedName.contains(normalizedQuery) ||
                entry.normalizedPhone.contains(normalizedQuery) ||
                (digitQuery != null && entry.phoneKey?.let(digitQuery::matches) == true)
            ) {
                result += entry.client
            }
        }
        return result
    }

    companion object {
        fun from(clients: List<ClientEntity>): IndexedClientSearch = IndexedClientSearch(
            clients = clients,
            entries = clients.map { client ->
                Entry(
                    client = client,
                    normalizedName = normalizeSearchText(client.name),
                    normalizedPhone = normalizeSearchText(client.phone),
                    phoneKey = preparePhoneSearchKey(client.phone),
                )
            },
        )
    }
}

/** Formata telefones brasileiros mantendo números estrangeiros ou parciais sem destruir o texto salvo. */
internal fun formatPhone(raw: String): String {
    val trimmed = stripPhoneInvisibleAndControls(raw).trim(::isPhoneWhitespace)
    if (trimmed.isEmpty()) return ""
    if (hasUnicodeLetter(trimmed) ||
        trimmed.any { it == ',' || it == ';' || it == '#' || it == '*' }
    ) {
        return safeTake(trimmed, MAX_DISPLAY_PHONE_LENGTH)
    }
    if (trimmed.startsWith("00")) return safeTake(trimmed, MAX_DISPLAY_PHONE_LENGTH)
    val digits = digitsOnly(trimmed)
    if (trimmed.startsWith("+")) {
        if (!startsWithExplicitBrazilDdi(trimmed, digits) || !hasValidExplicitBrazilDdiDigits(digits)) {
            return safeTake(trimmed, MAX_DISPLAY_PHONE_LENGTH)
        }
        val afterDdi = digits.drop(2)
        val local = if (afterDdi.startsWith("0")) afterDdi.drop(1) else afterDdi
        return when (local.length) {
            11 -> "(${local.substring(0, 2)}) ${local.substring(2, 7)}-${local.substring(7)}"
            10 -> "(${local.substring(0, 2)}) ${local.substring(2, 6)}-${local.substring(6)}"
            else -> safeTake(trimmed, MAX_DISPLAY_PHONE_LENGTH)
        }
    }
    val local = stripBrazilDdi(digits)
    if ((local.length == 10 || local.length == 11) && (local.startsWith("0") || !isBrazilianDdd(local))) {
        return safeTake(trimmed, MAX_DISPLAY_PHONE_LENGTH)
    }
    return when (local.length) {
        11 -> "(${local.substring(0, 2)}) ${local.substring(2, 7)}-${local.substring(7)}"
        10 -> "(${local.substring(0, 2)}) ${local.substring(2, 6)}-${local.substring(6)}"
        9 -> "${local.substring(0, 5)}-${local.substring(5)}"
        8 -> "${local.substring(0, 4)}-${local.substring(4)}"
        else -> safeTake(trimmed, MAX_DISPLAY_PHONE_LENGTH)
    }
}

/** Extrai 1 ou 2 iniciais maiúsculas para o avatar circular, ignorando emojis e símbolos por code point. */
internal fun nameInitials(name: String, maxChars: Int = 2): String {
    fun firstLetterOrDigit(part: String): String? {
        var index = 0
        while (index < part.length) {
            val codePoint = Character.codePointAt(part, index)
            if (Character.isLetterOrDigit(codePoint)) {
                return String(Character.toChars(codePoint))
            }
            index += Character.charCount(codePoint)
        }
        return null
    }

    val cleaned = stripControlAndInvisibleMarks(name, preserveZwj = true)
    val initials = Normalizer.normalize(cleaned, Normalizer.Form.NFC)
        .trim()
        .split(SEARCH_WHITESPACE)
        .mapNotNull { firstLetterOrDigit(it) }
    if (initials.isEmpty()) return "?"
    if (maxChars <= 1 || initials.size == 1) {
        return initials.first().uppercase(CLIENT_LOCALE_PT_BR)
    }
    return "${initials.first()}${initials.last()}".uppercase(CLIENT_LOCALE_PT_BR)
}

/** Data curta em pt-BR sem ponto no mês (ex.: "28 nov", "3 dez", ou "15 dez 2025" em outro ano). */
internal fun formatShortDayMonth(date: LocalDate, referenceYear: Int = date.year): String {
    val base = "${date.dayOfMonth} ${SHORT_MONTHS_PT_BR[date.monthValue - 1]}"
    return if (date.year == referenceYear) base else "$base ${date.year}"
}

/**
 * Deriva a linha de histórico/retorno do cliente a partir dos agendamentos confirmados no fuso da agenda:
 * último início < agora = "Veio"; primeiro início >= agora = "volta"; "Novo cliente" sem nenhum confirmado.
 */
internal fun buildClientVisitSummary(
    clientId: String,
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
): ClientVisitSummary {
    val confirmed = appointments.filter { it.clientId == clientId && it.status == STATUS_CONFIRMED }
    return summarizeConfirmedAppointments(confirmed, nowEpochMs, zone)
}

/** Calcula em uma passada o resumo de visitas de todos os clientes que possuem agendamentos confirmados. */
internal fun buildClientVisitSummaries(
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
): Map<String, ClientVisitSummary> {
    if (appointments.isEmpty()) return emptyMap()
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
    return appointments
        .filter { it.status == STATUS_CONFIRMED }
        .groupBy { it.clientId }
        .mapValues { (_, list) -> summarizeConfirmedAppointments(list, nowEpochMs, zone, today) }
}

private fun summarizeConfirmedAppointments(
    confirmed: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
    today: LocalDate = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate(),
): ClientVisitSummary {
    if (confirmed.isEmpty()) return NEW_CLIENT_SUMMARY
    var lastPastMs: Long? = null
    var nextUpcomingMs: Long? = null
    for (appointment in confirmed) {
        val start = appointment.startsAtEpochMs
        if (start < nowEpochMs) {
            if (lastPastMs == null || start > lastPastMs) lastPastMs = start
        } else {
            if (nextUpcomingMs == null || start < nextUpcomingMs) nextUpcomingMs = start
        }
    }
    val lastDate = lastPastMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
    val nextDate = nextUpcomingMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
    val text = when {
        lastDate != null && nextDate != null ->
            "Veio ${formatShortDayMonth(lastDate, today.year)} · volta ${formatShortDayMonth(nextDate, today.year)}"
        lastDate != null ->
            "Veio ${formatShortDayMonth(lastDate, today.year)}"
        nextDate != null ->
            "Volta ${formatShortDayMonth(nextDate, today.year)}"
        else ->
            NEW_CLIENT_SUMMARY.text
    }
    return ClientVisitSummary(
        text = text,
        hasUpcoming = nextDate != null,
        isTodayUpcoming = nextDate != null && nextDate == today,
    )
}

/**
 * Deriva o estado curto exibido à direita da linha do cliente na lista:
 * - "Hoje, HH:mm" quando há horário confirmado hoje (primeiro de hoje ainda não passado; se todos de hoje já passaram, o último de hoje);
 * - "Amanhã, HH:mm" para o dia seguinte;
 * - "Qui, 18 dez" para os próximos 6 dias (2 a 6 dias à frente);
 * - "Volta 16 dez" para datas além disso;
 * - vazio quando não há horário confirmado hoje nem no futuro.
 * Agendamentos cancelados são ignorados.
 */
internal fun buildClientStatus(
    clientId: String,
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
): ClientStatusLabel {
    val confirmed = appointments.filter { it.clientId == clientId && it.status == STATUS_CONFIRMED }
    return summarizeClientStatus(confirmed, nowEpochMs, zone)
}

/** Calcula em uma passada o estado curto de clientes cujos agendamentos confirmados já foram agrupados. */
internal fun buildClientStatusesFromGrouped(
    confirmedByClient: Map<String, List<AppointmentEntity>>,
    nowEpochMs: Long,
    zone: ZoneId,
): Map<String, ClientStatusLabel> {
    if (confirmedByClient.isEmpty()) return emptyMap()
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
    val todayStartMs = today.atStartOfDay(zone).toInstant().toEpochMilli()
    // +2 dias no limite superior cobre zonas IANA com fall-back cruzando meia-noite para trás.
    val todayWindowEndMs = today.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
    return confirmedByClient.mapValues { (_, list) ->
        summarizeClientStatus(list, nowEpochMs, zone, today, todayStartMs, todayWindowEndMs)
    }
}

/** Calcula em uma passada o estado curto de todos os clientes que possuem agendamentos confirmados. */
internal fun buildClientStatuses(
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
): Map<String, ClientStatusLabel> {
    if (appointments.isEmpty()) return emptyMap()
    val confirmedByClient = appointments
        .filter { it.status == STATUS_CONFIRMED }
        .groupBy { it.clientId }
    return buildClientStatusesFromGrouped(confirmedByClient, nowEpochMs, zone)
}

private fun summarizeClientStatus(
    confirmed: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
    today: LocalDate = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate(),
    todayStartMs: Long = today.atStartOfDay(zone).toInstant().toEpochMilli(),
    todayWindowEndMs: Long = today.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli(),
): ClientStatusLabel {
    if (confirmed.isEmpty()) return EMPTY_CLIENT_STATUS

    var firstTodayUpcomingMs: Long? = null
    var lastTodayPastMs: Long? = null
    var nextFutureMs: Long? = null

    for (appointment in confirmed) {
        val start = appointment.startsAtEpochMs
        // Limites amplos (+2 dias) evitam converter o fuso de horários antigos ou muito distantes,
        // e o filtro por toLocalDate() impede classificar fall-back pós-meia-noite do dia anterior como hoje.
        if (start < todayStartMs) continue
        if (start < todayWindowEndMs) {
            val startDate = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
            if (startDate.isBefore(today)) continue
            if (startDate == today) {
                if (start >= nowEpochMs) {
                    if (firstTodayUpcomingMs == null || start < firstTodayUpcomingMs) {
                        firstTodayUpcomingMs = start
                    }
                } else {
                    if (lastTodayPastMs == null || start > lastTodayPastMs) {
                        lastTodayPastMs = start
                    }
                }
                continue
            }
        }
        if (nextFutureMs == null || start < nextFutureMs) {
            nextFutureMs = start
        }
    }

    val todayMs = firstTodayUpcomingMs ?: lastTodayPastMs
    if (todayMs != null) {
        val time = Instant.ofEpochMilli(todayMs).atZone(zone).toLocalTime()
        return ClientStatusLabel(
            text = "Hoje, ${time.format(CLIENT_TIME_FORMATTER)}",
            isToday = true,
        )
    }

    val futureMs = nextFutureMs ?: return EMPTY_CLIENT_STATUS
    val futureZoned = Instant.ofEpochMilli(futureMs).atZone(zone)
    val futureDate = futureZoned.toLocalDate()
    val daysAhead = ChronoUnit.DAYS.between(today, futureDate)
    val text = when {
        daysAhead == 1L -> "Amanhã, ${futureZoned.toLocalTime().format(CLIENT_TIME_FORMATTER)}"
        daysAhead in 2L..SHORT_STATUS_WEEKDAY_MAX_DAYS ->
            "${CLIENT_SHORT_WEEKDAYS_PT_BR[futureDate.dayOfWeek.value - 1]}, ${formatShortDayMonth(futureDate, today.year)}"
        else -> "Volta ${formatShortDayMonth(futureDate, today.year)}"
    }
    return ClientStatusLabel(
        text = text,
        isToday = false,
    )
}
