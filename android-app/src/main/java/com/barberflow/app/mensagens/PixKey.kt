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

/** Devolve a chave pronta para salvar, ou `null` quando inválida ou com mais de uma leitura possível. */
internal fun normalizePixKey(raw: String): String? {
    if (raw.any { it == '\n' || it == '\r' }) return null
    val trimmed = raw.trim()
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
    if (trimmed.startsWith('+')) {
        // +55 é Brasil: mesmas regras do celular sem "+" (DDD válido, 9 na frente com 11 dígitos).
        // Com +55 o DDD é obrigatório: "+55 99999-1234" viraria DDD 55 e mandaria o Pix para outra pessoa.
        if (digits.startsWith("55")) return if (digits.length in 12..13) brazilianPhone(digits) else null
        // Nenhum código de país começa com 0 (E.164: +[1-9]...).
        return if (digits.length in 10..15 && digits[0] != '0') "+$digits" else null
    }
    if ('(' in trimmed || ')' in trimmed) return brazilianPhone(digits)

    return when (digits.length) {
        // 11 números sem máscara de CPF: se fecha CPF E tem cara de celular, é ambíguo — recusa. Só CPF, é CPF;
        // só cara de celular, é celular.
        11 -> when {
            isValidCpf(digits) && looksLikeCellphone(digits) -> null
            isValidCpf(digits) -> digits
            else -> brazilianPhone(digits)
        }
        // 14 números sem máscara: só CNPJ, e só se não começa com 0 (0 + operadora + celular fecharia por acaso).
        14 -> if (digits[0] != '0' && trimmed.all { it.isDigit() } && isValidCnpj(digits)) digits else null
        10, 12, 13 -> brazilianPhone(digits)
        else -> null
    }
}

/** Celular/telefone brasileiro: DDD (11–99) + 8 ou 9 dígitos, com ou sem o 55 na frente. */
private fun brazilianPhone(digits: String): String? {
    val national = when {
        digits.length in 12..13 && digits.startsWith("55") -> digits.substring(2)
        else -> digits
    }
    if (national.length !in 10..11 || national[0] == '0' || national[1] == '0') return null
    if (national.length == 11 && national[2] != '9') return null
    return "+55$national"
}

private fun looksLikeCellphone(digits: String): Boolean =
    digits.length == 11 && digits[0] != '0' && digits[1] != '0' && digits[2] == '9'


/** Como a chave salva vai ser lida pelo banco, para o dono conferir antes de valer. */
internal fun describePixKey(key: String): String = when {
    '@' in key -> "E-mail"
    key.startsWith("+") -> "Celular"
    key.length == 11 && key.all { it.isDigit() } -> "CPF"
    key.length == 14 -> "CNPJ"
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
