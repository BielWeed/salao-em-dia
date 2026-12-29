package com.barberflow.app.mensagens

import java.util.Locale

/*
 * Leitura da chave Pix que o dono digita. Regra de ouro: a chave errada manda dinheiro para OUTRA pessoa,
 * então só se aceita o que tem UMA leitura possível. Lista branca dos 5 tipos de chave do Pix
 * (CPF, CNPJ, celular, e-mail, chave aleatória); qualquer coisa ambígua ou fora deles volta null e o dono
 * digita de novo no formato sem dúvida (CPF com pontos, celular com DDD entre parênteses).
 */

private val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
private val CPF_MASK = Regex("^\\d{3}\\.\\d{3}\\.\\d{3}-\\d{2}$")
private val CNPJ_MASK = Regex("^[0-9A-Za-z]{2}\\.[0-9A-Za-z]{3}\\.[0-9A-Za-z]{3}/[0-9A-Za-z]{4}-\\d{2}$")
// Parte local sem ponto na ponta nem ponto duplo; domínio com rótulos não vazios e terminação de 2+ letras.
private val EMAIL_REGEX = Regex(
    "^[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*@" +
        "([A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?\\.)+[A-Za-z]{2,}$",
)
private val PHONE_CHARS = Regex("^\\+?[\\d\\s()\\-]+$")
// Só os jeitos em que se escreve celular daqui: [55] DDD (com ou sem parênteses) e 9 + 4 + 4 números, ou
// 3 + 3 + 3 separados. Contar os dígitos
// não basta: com um a mais, "55 99234-56780" vira um telefone que existe, de outra pessoa.
private const val COUNTRY_AND_AREA = "^(?:\\+?55[\\s-]*)?(?:\\(\\s*(\\d{2})\\s*\\)|(\\d{2}))[\\s-]*"
private val CELLPHONE = Regex("$COUNTRY_AND_AREA(9[\\s-]*\\d{4}[\\s-]*\\d{4}|9\\d{2}[\\s-]+\\d{3}[\\s-]+\\d{3})$")
private val LANDLINE = Regex("$COUNTRY_AND_AREA([2-5]\\d{3}[\\s-]*\\d{4})$")
// "+34 99999-1234" ou "+5 34 99999-1234": o 55 ficou faltando. Com o "+", 34 e 53 viram Espanha e Cuba.
private val PLUS_WITHOUT_55 = Regex("^\\+5?(\\d{2})9\\d{8}$")
private val AREA_CODES = (
    (11..19) + listOf(21, 22, 24, 27, 28) + (31..35) + listOf(37, 38) + (41..49) + listOf(51, 53, 54, 55) + (61..69) +
        listOf(71, 73, 74, 75, 77, 79) + (81..89) + (91..99)
    ).map { it.toString() }.toSet()

private fun isInvisibleOrControlPixChar(ch: Char): Boolean =
    ch == '\u00AD' ||
        ch == '\u034F' ||
        ch == '\u061C' ||
        ch == '\u180E' ||
        ch in '\u200B'..'\u200F' ||
        ch in '\u202A'..'\u202E' ||
        ch in '\u2060'..'\u2069' ||
        ch == '\uFEFF' ||
        ch in '\u0000'..'\u0008' ||
        ch in '\u000E'..'\u001F' ||
        ch in '\u007F'..'\u0084' ||
        ch in '\u0086'..'\u009F'

private fun isPixLineBreak(ch: Char): Boolean =
    ch == '\n' || ch == '\r' || ch == '\u0085' || ch == '\u2028' || ch == '\u2029'

private fun isPixSpace(ch: Char): Boolean =
    ch == '\u00A0' || ch == '\u2007' || ch == '\u202F' || Character.isSpaceChar(ch)

/**
 * Remove marcas invisíveis/bidi e controles C0/DEL/C1 (preservando `_`, `*`, `~`, `` ` ``, `+`, `.`, `-`, `@`
 * de e-mails Pix), normaliza espaços Unicode (`\u00A0`, `\u2007`, `\u202F`, etc.) para espaço comum e apara
 * as pontas (incluindo quebras de linha como `\u0085`, que não é whitespace na JVM).
 */
private fun cleanPixKey(raw: String): String {
    val out = StringBuilder(raw.length)
    for (ch in raw) {
        when {
            isInvisibleOrControlPixChar(ch) -> Unit
            isPixSpace(ch) -> out.append(' ')
            else -> out.append(ch)
        }
    }
    return out.toString().trim { it.isWhitespace() || isPixLineBreak(it) }
}

/** Devolve a chave pronta para salvar, ou `null` quando inválida ou com mais de uma leitura possível. */
internal fun normalizePixKey(raw: String): String? {
    if (raw.any(::isPixLineBreak)) return null
    val trimmed = cleanPixKey(raw)
    if (trimmed.isEmpty() || trimmed.length > 77) return null

    if ('@' in trimmed) return if (EMAIL_REGEX.matches(trimmed)) trimmed.lowercase(Locale.ROOT) else null
    if (UUID_REGEX.matches(trimmed)) return trimmed.lowercase(Locale.ROOT)
    if (CPF_MASK.matches(trimmed)) {
        val digits = trimmed.filter { it.isDigit() }
        return if (isValidCpf(digits)) digits else null
    }
    if (CNPJ_MASK.matches(trimmed)) {
        val chars = trimmed.filter { it.isLetterOrDigit() }.uppercase(Locale.ROOT)
        return if (isValidCnpj(chars)) chars else null
    }
    // CNPJ alfanumérico (2026) colado sem máscara: 14 letras/números com pelo menos uma letra — não lê como CPF nem telefone.
    if (trimmed.length == 14 && trimmed.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' } && trimmed.any { it.isLetter() }) {
        val chars = trimmed.uppercase(Locale.ROOT)
        return if (isValidCnpj(chars)) chars else null
    }
    if (!PHONE_CHARS.matches(trimmed)) return null

    val digits = trimmed.filter { it.isDigit() }
    // "+" ou parênteses só existem em telefone: uma leitura só.
    if (trimmed.startsWith('+') && !digits.startsWith("55")) {
        if (PLUS_WITHOUT_55.matchEntire("+$digits")?.groupValues?.get(1) in AREA_CODES) return null
        // Nenhum código de país começa com 0 (E.164: +[1-9]...). 14 números é o +55 com um a mais: "+595 34 99999-1234".
        return if (digits.length in 10..13 && digits[0] != '0') "+$digits" else null
    }
    if (trimmed.startsWith('+') || '(' in trimmed || ')' in trimmed) return brazilianPhone(trimmed)

    return when (digits.length) {
        // 11 números sem máscara de CPF: se fecha CPF E tem cara de celular, é ambíguo — recusa. Só CPF, é CPF;
        // só cara de celular, é celular.
        11 -> when {
            isValidCpf(digits) && looksLikeCellphone(digits) -> null
            isValidCpf(digits) -> digits
            else -> brazilianPhone(trimmed)
        }
        // 14 números sem máscara: só CNPJ, e só se não começa com 0 (0 + operadora + celular fecharia por acaso).
        14 -> if (digits[0] != '0' && trimmed.all { it.isDigit() } && isValidCnpj(digits)) digits else null
        else -> brazilianPhone(trimmed)
    }
}

/** Celular brasileiro com DDD que existe, com ou sem o 55 na frente. */
private fun brazilianPhone(raw: String): String? {
    val (areaInParens, bareArea, number) = CELLPHONE.matchEntire(raw)?.destructured ?: return null
    val area = areaInParens + bareArea
    return if (area in AREA_CODES) "+55$area${number.filter { it.isDigit() }}" else null
}

/** Telefone fixo: o Pix só aceita chave de CELULAR, então o cliente nunca conseguiria pagar para ele. Só serve para explicar a recusa. */
internal fun isLandlinePixKey(raw: String): Boolean {
    if (raw.any(::isPixLineBreak)) return false
    val (areaInParens, bareArea) = LANDLINE.matchEntire(cleanPixKey(raw))?.destructured ?: return false
    return areaInParens + bareArea in AREA_CODES
}

/**
 * Chave de telefone daqui salva por versão antiga que hoje seria recusada: fixo, 8 números sem o 9, DDD que não existe.
 * Só olha o +55: um CPF antigo salvo com pontos continua valendo.
 */
internal fun isUnpayableSavedPhone(key: String): Boolean {
    val cleaned = cleanPixKey(key)
    return isLandlinePixKey(key) || ('@' !in cleaned && cleaned.startsWith("+55") && normalizePixKey(key) == null)
}

/**
 * "+34 99999-1234" salvo por versão antiga: quase sempre faltou o 55, e o dinheiro iria para um telefone da Espanha.
 * Pode ser mesmo de fora (Peru e Paraguai têm celular com a mesma cara), então só pede para conferir.
 */
internal fun mayBeMissing55(key: String): Boolean {
    val cleaned = cleanPixKey(key)
    return '@' !in cleaned && cleaned.startsWith("+") && !cleaned.startsWith("+55") && normalizePixKey(key) == null
}

/** Pode ser certo (dono de fora), mas quase sempre é erro de digitação: a tela precisa dizer isso ANTES de salvar. */
internal fun isForeignPhoneKey(key: String): Boolean {
    val cleaned = cleanPixKey(key)
    return '@' !in cleaned && cleaned.startsWith("+") && !cleaned.startsWith("+55")
}

private fun looksLikeCellphone(digits: String): Boolean =
    digits.length == 11 && digits[0] != '0' && digits[1] != '0' && digits[2] == '9'


/** Como a chave salva vai ser lida pelo banco, para o dono conferir antes de valer. */
internal fun describePixKey(key: String): String {
    val cleaned = cleanPixKey(key)
    return when {
        '@' in cleaned -> "E-mail"
        isForeignPhoneKey(cleaned) -> "telefone de outro país"
        cleaned.startsWith("+") -> "Celular"
        CPF_MASK.matches(cleaned) || (cleaned.length == 11 && cleaned.all { it.isDigit() }) -> "CPF"
        CNPJ_MASK.matches(cleaned) || (cleaned.length == 14 && cleaned.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' }) -> "CNPJ"
        UUID_REGEX.matches(cleaned) -> "Chave aleatória"
        else -> "Chave"
    }
}

internal fun isValidCpf(digits: String): Boolean {
    if (digits.length != 11 || digits.any { !it.isDigit() } || digits.all { it == digits[0] }) return false
    val n = digits.map { it - '0' }
    fun check(len: Int): Int {
        val sum = (0 until len).sumOf { n[it] * (len + 1 - it) }
        val rest = (sum * 10) % 11
        return if (rest == 10) 0 else rest
    }
    return check(9) == n[9] && check(10) == n[10]
}

/** CNPJ numérico ou alfanumérico (2026): cada caractere vale código ASCII − 48; os 2 verificadores são dígitos. */
internal fun isValidCnpj(chars: String): Boolean {
    if (chars.length != 14 || !chars.takeLast(2).all { it.isDigit() } || chars.any { !(it.isDigit() || it in 'A'..'Z') }) return false
    if (chars.all { it == chars[0] }) return false
    val n = chars.map { it.code - 48 }
    fun check(len: Int): Int {
        val weights = if (len == 12) listOf(5, 4, 3, 2, 9, 8, 7, 6, 5, 4, 3, 2) else listOf(6, 5, 4, 3, 2, 9, 8, 7, 6, 5, 4, 3, 2)
        val rest = (0 until len).sumOf { n[it] * weights[it] } % 11
        return if (rest < 2) 0 else 11 - rest
    }
    return check(12) == n[12] && check(13) == n[13]
}
