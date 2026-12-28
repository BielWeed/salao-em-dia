package com.barberflow.app.update

import java.net.URI
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Public configuration independent of commercial/license signing material. */
class UpdateConfiguration(val manifestUrl: String, val publicKey: String) {
    val origin: URI = secureUri(manifestUrl)
    val verificationKey: ECPublicKey
    init {
        verificationKey = try {
            require(publicKey.length in 1..1024)
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decodeCanonicalBase64(publicKey))) as ECPublicKey
            val curve = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
            require(key.params.curve == curve.curve && key.params.generator == curve.generator && key.params.order == curve.order && key.params.cofactor == curve.cofactor)
            key
        } catch (_: Exception) { throw IllegalArgumentException("Invalid update public key") }
    }
    companion object {
        fun secureUri(value: String): URI = try {
            require(value.length in 1..2048 && value.none { it.isWhitespace() || it.code < 32 })
            URI(value).also {
                require(
                    it.scheme != null &&
                        it.scheme.equals("https", ignoreCase = true) &&
                        !it.host.isNullOrBlank() &&
                        it.userInfo == null &&
                        it.rawUserInfo == null &&
                        !it.rawAuthority.orEmpty().contains('@') &&
                        it.fragment == null &&
                        it.rawFragment == null &&
                        it.port in listOf(-1, 443),
                )
            }
        } catch (_: Exception) { throw IllegalArgumentException("Invalid update URL") }
    }
}

data class VerifiedUpdate(val versionCode: Int, val versionName: String, val downloadUrl: String, val sha256: String, val expiresAt: Long)

/**
 * O que UMA leitura do manifesto do canal trouxe: a versão nova, se houver ([update]; nula quando o manifesto é da versão instalada
 * ou de uma mais velha), e o carimbo `issuedAt` de quando ele foi assinado ([issuedAt]), que existe mesmo sem versão nova.
 *
 * É o carimbo que diz se a leitura é mais NOVA ou mais VELHA que outra: sem ele, "nenhuma versão nova" é o mesmo resultado para um
 * canal que retirou a versão e para um cache de CDN que ainda serve o manifesto antigo. [UNKNOWN_ISSUED_AT] (leitura sem carimbo,
 * como a de uma costura de teste) nunca prova nada sobre o canal.
 */
data class ManifestReading(val update: VerifiedUpdate?, val issuedAt: Long) {
    companion object {
        const val UNKNOWN_ISSUED_AT: Long = 0L

        fun withoutStamp(update: VerifiedUpdate?): ManifestReading = ManifestReading(update, UNKNOWN_ISSUED_AT)

        /**
         * Uma leitura que DEU CERTO e veio sem a versão prova que o canal RETIROU uma oferta guardada com [offerIssuedAt] (o `issuedAt`
         * do manifesto que a trouxe)? Só se o manifesto lido foi assinado no mesmo instante ou depois: um CDN atrasado, ou uma consulta
         * que começou antes de o vigia anunciar a versão, também responde "sem versão nova", com um manifesto MAIS VELHO (caça K3b).
         * - Oferta carimbada: exige leitura carimbada e `>=`. Leitura sem carimbo ([UNKNOWN_ISSUED_AT]) nunca prova nada contra ela.
         * - Oferta SEM carimbo (a do cache da 0.5.32 e anteriores): não há como comparar, e vale o comportamento de antes: a primeira
         *   leitura que deu certo a retira. A alternativa (nunca retirar) deixaria um APK retirado instalável até a oferta vencer
         *   (até 180 dias); o custo de errar para este lado é pequeno e se desfaz sozinho, porque a próxima leitura boa traz a versão
         *   de volta (já com carimbo).
         */
        fun provesWithdrawal(offerIssuedAt: Long, readingIssuedAt: Long): Boolean =
            offerIssuedAt <= UNKNOWN_ISSUED_AT || (readingIssuedAt > UNKNOWN_ISSUED_AT && readingIssuedAt >= offerIssuedAt)
    }
}

/** Lançada quando o manifesto tem assinatura e campos íntegros, mas está fora da janela de validade para o relógio atual. */
class UpdateManifestValidityException(
    message: String = "Update manifest outside validity window",
) : IllegalArgumentException(message)

class UpdateVerifier(private val config: UpdateConfiguration) {
    fun verify(envelope: String, packageName: String, currentVersion: Int, now: Long): VerifiedUpdate? =
        verifyReading(envelope, packageName, currentVersion, now).update

    /** Como [verify], mas devolve também o `issuedAt` do manifesto lido (ver [ManifestReading]). */
    fun verifyReading(envelope: String, packageName: String, currentVersion: Int, now: Long): ManifestReading = try {
        require(envelope.toByteArray(Charsets.UTF_8).size <= MAX_BYTES && currentVersion > 0)
        // Remove apenas um único BOM inicial, após validar o tamanho bruto em UTF-8.
        val cleanEnvelope = envelope.removePrefix("\uFEFF")
        val outer = StrictManifestJson.parseObject(cleanEnvelope)
        require(outer.keys == EXPECTED_OUTER_KEYS)
        val bytes = decodeCanonicalBase64(outer.strictString("payload"))
        val signature = decodeCanonicalBase64(outer.strictString("signature"))
        require(bytes.size in 1..8192 && signature.size in 8..72)
        require(Signature.getInstance("SHA256withECDSA").run { initVerify(config.verificationKey); update(bytes); verify(signature) })
        val payloadText = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        val data = StrictManifestJson.parseObject(payloadText)
        require(data.keys == EXPECTED_PAYLOAD_KEYS)
        require(data.strictString("packageName") == packageName)
        val version = data.strictLong("versionCode").also { require(it in 1..Int.MAX_VALUE.toLong()) }.toInt()
        val name = data.strictString("versionName").also { require(VERSION_NAME_REGEX.matches(it)) }
        val issued = data.strictLong("issuedAt")
        val expires = data.strictLong("expiresAt")
        require(issued > 0 && expires > issued && expires - issued <= MAX_VALIDITY_MS)
        val url = data.strictString("downloadUrl")
        UpdateConfiguration.secureUri(url)
        val sha = data.strictString("sha256").also { require(SHA256_HEX_REGEX.matches(it)) }
        if (now < 0 || issued > now || expires <= now) {
            throw UpdateManifestValidityException()
        }
        ManifestReading(if (version > currentVersion) VerifiedUpdate(version, name, url, sha, expires) else null, issued)
    } catch (validity: UpdateManifestValidityException) {
        throw validity
    } catch (_: Exception) {
        throw IllegalArgumentException("Update manifest rejected")
    }

    companion object {
        const val MAX_BYTES = 16384
        const val MAX_VALIDITY_DAYS = 180L
        const val MAX_VALIDITY_MS = MAX_VALIDITY_DAYS * 86_400_000L
        private val EXPECTED_OUTER_KEYS = setOf("payload", "signature")
        private val VERSION_NAME_REGEX = Regex("[0-9A-Za-z][0-9A-Za-z.+_-]{0,39}")
        private val SHA256_HEX_REGEX = Regex("[a-f0-9]{64}")
        private val EXPECTED_PAYLOAD_KEYS = setOf(
            "packageName",
            "versionCode",
            "versionName",
            "issuedAt",
            "expiresAt",
            "downloadUrl",
            "sha256",
        )
    }
}

private fun decodeCanonicalBase64(value: String): ByteArray {
    require(value.isNotEmpty() && value.length % 4 == 0)
    require(value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' })
    val decoded = Base64.getDecoder().decode(value)
    require(Base64.getEncoder().encodeToString(decoded) == value)
    return decoded
}

private fun Map<String, Any?>.strictString(key: String): String =
    (this[key] as? String) ?: throw IllegalArgumentException("Invalid string")

private fun Map<String, Any?>.strictLong(key: String): Long = when (val value = this[key]) {
    is Int -> value.toLong()
    is Long -> value
    else -> throw IllegalArgumentException("Invalid integer")
}

/**
 * Parser JSON estrito (RFC 8259) sem dependência cruzada com `:license-tool`.
 *
 * Não depende de `org.json.JSONTokener`/`JSONObject` porque, no Android, `nextClean()` ignora
 * comentários (`//`, `/* */`, `#`) e `JSONObject` aceita chaves duplicadas silenciosamente.
 */
internal object StrictManifestJson {
    private const val MAX_DEPTH = 32

    fun parseObject(json: String): LinkedHashMap<String, Any?> {
        val parser = Parser(json)
        val value = parser.readValue(depth = 0)
        parser.skipWhitespace()
        require(parser.isAtEnd()) { "Trailing JSON content" }
        @Suppress("UNCHECKED_CAST")
        return value as? LinkedHashMap<String, Any?> ?: throw IllegalArgumentException("Expected JSON object")
    }

    private class Parser(private val input: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= input.length

        fun skipWhitespace() {
            while (pos < input.length) {
                when (input[pos]) {
                    ' ', '\t', '\n', '\r' -> pos++
                    else -> return
                }
            }
        }

        fun readValue(depth: Int): Any? {
            require(depth <= MAX_DEPTH) { "JSON nested too deeply" }
            skipWhitespace()
            require(!isAtEnd()) { "Unexpected end of JSON" }
            return when (val ch = input[pos]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> throw IllegalArgumentException("Unexpected JSON character: '$ch'")
            }
        }

        private fun readObject(depth: Int): LinkedHashMap<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!isAtEnd() && input[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                require(!isAtEnd() && input[pos] == '"') { "Expected JSON object key" }
                val key = readString()
                require(!map.containsKey(key)) { "Duplicate JSON key" }
                skipWhitespace()
                expect(':')
                map[key] = readValue(depth)
                skipWhitespace()
                require(!isAtEnd()) { "Unterminated JSON object" }
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' in JSON object")
                }
            }
        }

        private fun readArray(depth: Int): ArrayList<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (!isAtEnd() && input[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(readValue(depth))
                skipWhitespace()
                require(!isAtEnd()) { "Unterminated JSON array" }
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' in JSON array")
                }
            }
        }

        private fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        require(!isAtEnd()) { "Incomplete JSON escape" }
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val unit = readUnicodeEscape()
                                when {
                                    unit.isHighSurrogate() -> {
                                        require(pos + 2 <= input.length && input[pos] == '\\' && input[pos + 1] == 'u') {
                                            "Unpaired high surrogate in JSON string"
                                        }
                                        pos += 2
                                        val low = readUnicodeEscape()
                                        require(low.isLowSurrogate()) {
                                            "High surrogate not followed by low surrogate in JSON string"
                                        }
                                        sb.append(unit)
                                        sb.append(low)
                                    }
                                    unit.isLowSurrogate() -> {
                                        throw IllegalArgumentException("Unpaired low surrogate in JSON string")
                                    }
                                    else -> sb.append(unit)
                                }
                            }
                            else -> throw IllegalArgumentException("Invalid JSON escape")
                        }
                    }
                    ch.code < 0x20 -> throw IllegalArgumentException("Unescaped control character in JSON string")
                    ch.isHighSurrogate() -> {
                        require(!isAtEnd() && input[pos].isLowSurrogate()) {
                            "Unpaired high surrogate in JSON string"
                        }
                        sb.append(ch)
                        sb.append(input[pos++])
                    }
                    ch.isLowSurrogate() -> {
                        throw IllegalArgumentException("Unpaired low surrogate in JSON string")
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun readUnicodeEscape(): Char {
            require(pos + 4 <= input.length) { "Incomplete JSON unicode escape" }
            val hex = input.substring(pos, pos + 4)
            require(hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                "Invalid JSON unicode escape"
            }
            val codeUnit = hex.toInt(16)
            pos += 4
            return codeUnit.toChar()
        }

        private fun readLiteral(literal: String, result: Any?): Any? {
            require(input.startsWith(literal, pos)) { "Invalid JSON literal" }
            pos += literal.length
            return result
        }

        private fun readNumber(): Number {
            val start = pos
            if (input[pos] == '-') pos++
            require(!isAtEnd()) { "Invalid JSON number" }
            if (input[pos] == '0') {
                pos++
                require(isAtEnd() || input[pos] !in '0'..'9') { "Leading zero in JSON number" }
            } else if (input[pos] in '1'..'9') {
                while (!isAtEnd() && input[pos] in '0'..'9') pos++
            } else {
                throw IllegalArgumentException("Invalid JSON number")
            }

            var isFloating = false
            if (!isAtEnd() && input[pos] == '.') {
                isFloating = true
                pos++
                require(!isAtEnd() && input[pos] in '0'..'9') { "Invalid JSON fraction" }
                while (!isAtEnd() && input[pos] in '0'..'9') pos++
            }
            if (!isAtEnd() && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloating = true
                pos++
                if (!isAtEnd() && (input[pos] == '+' || input[pos] == '-')) pos++
                require(!isAtEnd() && input[pos] in '0'..'9') { "Invalid JSON exponent" }
                while (!isAtEnd() && input[pos] in '0'..'9') pos++
            }

            val raw = input.substring(start, pos)
            return if (isFloating) {
                raw.toDoubleOrNull()?.takeIf { it.isFinite() }
                    ?: throw IllegalArgumentException("Invalid JSON decimal")
            } else {
                raw.toLongOrNull() ?: throw IllegalArgumentException("JSON integer out of range")
            }
        }

        private fun expect(expected: Char) {
            require(!isAtEnd() && input[pos] == expected) { "Expected '$expected' in JSON" }
            pos++
        }
    }
}
