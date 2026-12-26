package com.barberflow.licensing

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Identificador único do aparelho e formato legível para o barbeiro copiar e enviar ao dono.
 *
 * O código do aparelho tem 28 caracteres do alfabeto Base32 Crockford, exibidos em 7 grupos de 4
 * separados por hífen:
 *  - 26 caracteres de dados = os 128 bits do UUID + 2 bits de preenchimento (sempre zero) à direita;
 *  - 2 caracteres de conferência = (soma de (i+1)*v_i, i = 0..25, sobre os valores 0..31 dos
 *    caracteres de dados) mod 1021, em base 32 big-endian (valor 0..1020).
 *
 * 1021 é primo e maior que 31*26: trocar UM caractere de dados muda a soma por (i+1)*d, com
 * 0 < |d| <= 31 e i+1 <= 26, que nunca é múltiplo de 1021; trocar dois vizinhos de valores
 * diferentes muda a soma por v_i - v_(i+1), também nunca múltiplo. Logo esses dois erros são
 * SEMPRE recusados (erro nos próprios 2 caracteres de conferência também). Não há símbolos como
 * `*~$=`: eles quebram no WhatsApp e no `cmd`.
 */
object DeviceCode {
    private const val DOMAIN_PREFIX = "barber-flow/device/v1|"
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private const val DATA_LENGTH = 26
    private const val CHECK_LENGTH = 2
    private const val TOTAL_LENGTH = DATA_LENGTH + CHECK_LENGTH
    private const val GROUP_SIZE = 4
    private const val CHECK_MODULUS = 1021

    /** ANDROID_ID que milhares de aparelhos antigos/emuladores compartilham: não identifica ninguém. */
    private const val BROKEN_ANDROID_ID = "9774d56d682e549c"

    /**
     * Identificador fixo (UUID v4) reservado para o código do revisor do Google Play.
     * Nunca coincide com um aparelho real (`deviceIdFor` gera sempre UUID versão 8).
     */
    val REVIEW_DEVICE_ID: UUID = UUID.fromString("7f4c9a2e-3b1d-4e85-9c6a-2d8f1b4e7a39")

    /** Limite máximo de validade (em dias) aceito para o código do revisor na versão Google Play. */
    const val REVIEW_MAX_DAYS = 400

    private val THREE = BigInteger.valueOf(3L)
    private val THIRTY_ONE = BigInteger.valueOf(31L)

    /**
     * Deriva um UUID estável (versão 8, variante RFC 4122) a partir do ANDROID_ID e do nome do
     * pacote do aplicativo. O ANDROID_ID é normalizado com `trim().lowercase(Locale.ROOT)`; lança
     * [IllegalArgumentException] se ele for vazio, o valor quebrado conhecido ou um único
     * caractere repetido (que não distingue um aparelho de outro).
     */
    fun deviceIdFor(androidId: String, packageName: String): UUID {
        val normalized = androidId.trim().lowercase(Locale.ROOT)
        require(normalized.isNotEmpty()) { "O identificador do aparelho não pode estar vazio." }
        require(normalized != BROKEN_ANDROID_ID) { "O identificador do aparelho é um valor genérico repetido em vários aparelhos." }
        require(normalized.any { it != normalized[0] }) {
            "O identificador do aparelho é um único caractere repetido."
        }
        require(packageName.isNotBlank()) { "O nome do pacote do aplicativo não pode estar vazio." }
        val input = "$DOMAIN_PREFIX$normalized|$packageName"
        val hash = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val bytes = hash.copyOfRange(0, 16)
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x80).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
        val buffer = ByteBuffer.wrap(bytes)
        return UUID(buffer.long, buffer.long)
    }

    /** Formata o UUID do aparelho em 7 grupos de 4 caracteres separados por hífen. */
    fun format(id: UUID): String {
        val padded = BigInteger(1, toBytes(id)).shiftLeft(2)
        val values = IntArray(DATA_LENGTH)
        var remaining = padded
        for (i in (DATA_LENGTH - 1) downTo 0) {
            values[i] = remaining.and(THIRTY_ONE).toInt()
            remaining = remaining.shiftRight(5)
        }
        val chars = CharArray(TOTAL_LENGTH)
        for (i in 0 until DATA_LENGTH) chars[i] = ALPHABET[values[i]]
        val check = checkValue(values)
        chars[DATA_LENGTH] = ALPHABET[check shr 5]
        chars[DATA_LENGTH + 1] = ALPHABET[check and 31]

        return buildString(TOTAL_LENGTH + TOTAL_LENGTH / GROUP_SIZE) {
            for (i in 0 until TOTAL_LENGTH) {
                if (i > 0 && i % GROUP_SIZE == 0) append('-')
                append(chars[i])
            }
        }
    }

    /**
     * Lê um código do aparelho digitado ou colado. Ignora hífens (inclusive traços tipográficos),
     * espaços (inclusive NBSP, espaços Unicode e quebras de linha), caracteres invisíveis de
     * formatação (ex.: espaço de largura zero) e maiúsculas/minúsculas; aceita O como 0 e I/L como
     * 1. Devolve null se o tamanho, o alfabeto, os bits de preenchimento ou a conferência estiverem
     * errados.
     */
    fun parse(text: String): UUID? {
        val cleaned = StringBuilder(TOTAL_LENGTH)
        for (ch in text) {
            if (ch == '-' || isAlternateDash(ch) || ch.isWhitespace() || Character.isSpaceChar(ch) ||
                ch.category == CharCategory.FORMAT
            ) continue
            if (cleaned.length >= TOTAL_LENGTH) return null
            // Só a-z ASCII: uppercaseChar() transformaria 'ı' (i turco sem ponto) em 'I' e o aceitaria.
            val upper = if (ch in 'a'..'z') (ch.code - 32).toChar() else ch
            cleaned.append(
                when (upper) {
                    'O' -> '0'
                    'I', 'L' -> '1'
                    else -> upper
                },
            )
        }
        if (cleaned.length != TOTAL_LENGTH) return null

        var padded = BigInteger.ZERO
        val values = IntArray(DATA_LENGTH)
        for (i in 0 until DATA_LENGTH) {
            val digit = ALPHABET.indexOf(cleaned[i])
            if (digit < 0) return null
            values[i] = digit
            padded = padded.shiftLeft(5).or(BigInteger.valueOf(digit.toLong()))
        }
        if (padded.and(THREE) != BigInteger.ZERO) return null

        val checkHigh = ALPHABET.indexOf(cleaned[DATA_LENGTH])
        val checkLow = ALPHABET.indexOf(cleaned[DATA_LENGTH + 1])
        if (checkHigh < 0 || checkLow < 0) return null

        if (((checkHigh shl 5) or checkLow) != checkValue(values)) return null

        val value128 = padded.shiftRight(2)
        return UUID(value128.shiftRight(64).toLong(), value128.toLong())
    }

    private fun isAlternateDash(ch: Char): Boolean =
        ch in '\u2010'..'\u2015' || ch == '\u2212' || ch == '\uFE58' || ch == '\uFE63' || ch == '\uFF0D'

    private fun toBytes(id: UUID): ByteArray =
        ByteBuffer.allocate(16).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()

    /** (soma de (i+1)*v_i) mod 1021, sobre os 26 valores de dados. */
    private fun checkValue(values: IntArray): Int {
        var sum = 0
        for (i in values.indices) sum += (i + 1) * values[i]
        return sum % CHECK_MODULUS
    }
}
