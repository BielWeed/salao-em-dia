package com.barberflow.app.mensagens

import java.util.Locale

private val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
private val DDD_HYPHEN_PHONE_REGEX = Regex("^\\d{2}[ -]+9?\\d{4}-\\d{4}$")

/**
 * Normaliza e valida a chave Pix informada pelo dono antes de salvar localmente.
 * Devolve a chave pronta para salvar ou `null` quando inválida.
 */
internal fun normalizePixKey(raw: String): String? {
    if (raw.any { it == '\n' || it == '\r' }) return null
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.length > 77) return null

    if ('@' in trimmed && trimmed.none { it.isWhitespace() }) {
        return trimmed.lowercase(Locale.ROOT)
    }

    if (trimmed.startsWith('+')) {
        val rest = trimmed.substring(1)
        if (rest.isNotEmpty() && rest.all { it.isDigit() || it in "()- " }) {
            val digits = rest.filter { it.isDigit() }
            if (digits.length in 10..15) {
                return "+$digits"
            }
        }
    }

    val isDddHyphenPhone = DDD_HYPHEN_PHONE_REGEX.matches(trimmed)

    if (!isDddHyphenPhone && trimmed.all { it.isDigit() || it in ".- " }) {
        val digits = trimmed.filter { it.isDigit() }
        if (digits.length == 11) {
            // 11 dígitos podem ser CPF ou celular com DDD. Com ponto ou traço é CPF; só números (ou espaços)
            // que fecham CPF E têm cara de celular são AMBÍGUOS: nunca adivinhar, porque a outra leitura é a
            // chave de outra pessoa. O dono digita de novo com pontuação.
            val punctuatedAsCpf = trimmed.any { it == '.' || it == '-' }
            val looksLikeCellphone = digits[2] == '9' && digits[0] != '0'
            if (isValidCpf(digits)) {
                return if (punctuatedAsCpf || !looksLikeCellphone) digits else null
            }
            if (punctuatedAsCpf || !looksLikeCellphone) return null
        }
    }

    if (trimmed.all { it.isDigit() || it in ".-/ " }) {
        val digits = trimmed.filter { it.isDigit() }
        if (digits.length == 14) {
            // CNPJ que começa com 0 só com pontuação: sem ela, "0 + DDD + celular" fecharia CNPJ por acaso.
            val punctuated = trimmed.any { it == '.' || it == '/' || it == '-' }
            if (digits[0] == '0' && !punctuated) return null
            return if (isValidCnpj(digits)) digits else null
        }
    }

    if (trimmed.all { it.isDigit() || it in "()- " }) {
        val digits = trimmed.filter { it.isDigit() }
        if (digits.length in 10..13) {
            return if (digits.length >= 12 && digits.startsWith("55")) "+$digits" else "+55$digits"
        }
    }

    if (UUID_REGEX.matches(trimmed)) {
        return trimmed.lowercase(Locale.ROOT)
    }

    if (trimmed.any { it.isWhitespace() }) return null
    return trimmed
}

/** Como a chave salva vai ser lida pelo banco, para o dono conferir antes de valer. */
internal fun describePixKey(key: String): String = when {
    '@' in key -> "E-mail"
    key.startsWith("+") -> "Celular"
    key.length == 11 && key.all { it.isDigit() } -> "CPF"
    key.length == 14 && key.all { it.isDigit() } -> "CNPJ"
    UUID_REGEX.matches(key) -> "Chave aleatória"
    else -> "Chave"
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

internal fun isValidCnpj(digits: String): Boolean {
    if (digits.length != 14 || digits.any { !it.isDigit() } || digits.all { it == digits[0] }) return false
    val n = digits.map { it - '0' }
    fun check(len: Int): Int {
        val weights = if (len == 12) listOf(5, 4, 3, 2, 9, 8, 7, 6, 5, 4, 3, 2) else listOf(6, 5, 4, 3, 2, 9, 8, 7, 6, 5, 4, 3, 2)
        val rest = (0 until len).sumOf { n[it] * weights[it] } % 11
        return if (rest < 2) 0 else 11 - rest
    }
    return check(12) == n[12] && check(13) == n[13]
}
