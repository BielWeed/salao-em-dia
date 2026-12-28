package com.barberflow.licensetool

import java.io.File
import java.io.FileInputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale

/** Metadados lidos do `output-metadata.json` produzido pelo Android Gradle Plugin. */
data class ApkMetadata(
    val applicationId: String,
    val versionCode: Int,
    val versionName: String,
)

/** Campos exatos do payload assinado de um manifesto de atualização. */
data class UpdateManifestPayload(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val issuedAt: Long,
    val expiresAt: Long,
    val downloadUrl: String,
    val sha256: String,
)

data class UpdateManifestRequest(
    val apkFile: File,
    val metadataFile: File,
    val downloadUrl: String,
    val outputFile: File,
    val validityDays: Int = UpdateManifestPublisher.DEFAULT_VALIDITY_DAYS,
    val previousManifestFile: File? = null,
    val expectedPublicKeyBase64: String? = null,
    val channelManifestFile: File? = null,
    val firstPublication: Boolean = false,
    val expectedPackageName: String? = null,
)

data class PublishedManifest(
    val payload: UpdateManifestPayload,
    val publicKeyBase64: String,
    val outputFile: File,
)

/**
 * Cópia das regras de validação de `UpdateConfiguration` + `UpdateVerifier` do app Android,
 * usada para auto-conferência local ao gerar `manifest.json` sem adicionar dependência de JSON externa.
 */
object UpdateManifestValidator {
    const val MAX_ENVELOPE_BYTES = 16_384
    const val MAX_PAYLOAD_BYTES = 8_192
    const val MIN_SIGNATURE_BYTES = 8
    const val MAX_SIGNATURE_BYTES = 72
    const val MAX_VALIDITY_DAYS = 180
    const val DAY_MS = 86_400_000L
    const val MAX_VALIDITY_MS = MAX_VALIDITY_DAYS.toLong() * DAY_MS

    private val EXPECTED_OUTER_KEYS = setOf("payload", "signature")
    private val EXPECTED_PAYLOAD_KEYS = setOf(
        "packageName",
        "versionCode",
        "versionName",
        "issuedAt",
        "expiresAt",
        "downloadUrl",
        "sha256",
    )
    internal val VERSION_NAME_REGEX = Regex("[0-9A-Za-z][0-9A-Za-z.+_-]{0,39}")
    internal val SHA256_REGEX = Regex("[a-f0-9]{64}")

    fun parsePublicKey(publicKeyBase64: String): ECPublicKey = try {
        require(publicKeyBase64.length in 1..1024)
        val key = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(decodeCanonicalBase64(publicKeyBase64)),
        ) as ECPublicKey
        requireP256(key.params)
        key
    } catch (_: Exception) {
        throw IllegalArgumentException("Chave pública de atualização inválida (esperado X.509 SPKI Base64 EC P-256).")
    }

    fun validateSecureHttpsUri(value: String): URI {
        val uri = try {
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
        } catch (_: Exception) {
            throw IllegalArgumentException(
                "URL de download inválida: use HTTPS na porta padrão (443), sem credenciais, espaços ou fragmento.",
            )
        }
        if (isBlockedDownloadHost(uri.host)) {
            throw IllegalArgumentException(
                "URL de download recusada: o endereço não pode apontar para este computador ou rede interna.",
            )
        }
        return uri
    }

    private fun isBlockedDownloadHost(rawHost: String): Boolean {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty()) return true
        val isBracketed = trimmed.startsWith("[") || trimmed.endsWith("]")
        if (isBracketed) {
            if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return true
            val ipv6 = parseIpv6Literal(trimmed.substring(1, trimmed.length - 1)) ?: return true
            return isBlockedIpv6(ipv6)
        }
        val host = trimmed.trimEnd('.').lowercase(Locale.ROOT)
        if (host.isEmpty()) return true
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host == "local" ||
            host.endsWith(".local")
        ) {
            return true
        }
        val ipv4 = parseIpv4Literal(host)
        if (ipv4 != null) {
            return isBlockedIpv4(ipv4)
        }
        return false
    }

    private fun isBlockedIpv4(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        return when {
            b0 == 0 -> true // 0.0.0.0/8 (unspecified / local host)
            b0 == 10 -> true // 10.0.0.0/8 (RFC 1918)
            b0 == 100 && b1 in 64..127 -> true // 100.64.0.0/10 (CGNAT RFC 6598)
            b0 == 127 -> true // 127.0.0.0/8 (loopback)
            b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 (link-local / metadata)
            b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12 (RFC 1918)
            b0 == 192 && b1 == 0 && b2 == 0 -> true // 192.0.0.0/24 (IETF protocol assignments)
            b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 (RFC 1918)
            b0 == 198 && b1 in 18..19 -> true // 198.18.0.0/15 (benchmarking)
            b0 in 224..239 -> true // 224.0.0.0/4 (multicast)
            b0 >= 240 -> true // 240.0.0.0/4 (reserved / broadcast)
            else -> false
        }
    }

    private fun isBlockedIpv6(bytes: ByteArray): Boolean {
        val allZero = bytes.all { it == 0.toByte() }
        if (allZero) return true // ::
        val isLoopback = (0 until 15).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()
        if (isLoopback) return true // ::1
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        val b4 = bytes[4].toInt() and 0xFF
        val b5 = bytes[5].toInt() and 0xFF
        if (b0 == 0x01 && b1 == 0x00 && (2 until 8).all { bytes[it] == 0.toByte() }) return true // 100::/64 (discard)
        if (b0 == 0x20 && b1 == 0x02) return true // 2002::/16 (6to4)
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) {
            if ((4 until 12).all { bytes[it] == 0.toByte() }) return true // 64:ff9b::/96 (NAT64 well-known)
            if (b4 == 0x00 && b5 == 0x01) return true // 64:ff9b:1::/48 (NAT64 local-use)
        }
        if ((b0 and 0xFE) == 0xFC) return true // fc00::/7 (unique local)
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true // fe80::/10 (link-local)
        if (b0 == 0xFF) return true // ff00::/8 (multicast)
        val isIpv4Translated = (0 until 8).all { bytes[it] == 0.toByte() } &&
            bytes[8] == 0xFF.toByte() &&
            bytes[9] == 0xFF.toByte() &&
            bytes[10] == 0.toByte() &&
            bytes[11] == 0.toByte()
        if (isIpv4Translated) return true // ::ffff:0:0:0/96 (IPv4-translated RFC 2765)
        val isIpv4Mapped = (0 until 10).all { bytes[it] == 0.toByte() } &&
            bytes[10] == 0xFF.toByte() &&
            bytes[11] == 0xFF.toByte()
        val isIpv4Compatible = (0 until 12).all { bytes[it] == 0.toByte() }
        if (isIpv4Mapped || isIpv4Compatible) {
            return isBlockedIpv4(bytes.copyOfRange(12, 16))
        }
        return false
    }

    /** Faz parsing sintático de IPv4 canônico e formas BSD (decimal, octal, hex, 1..4 partes) sem DNS. */
    private fun parseIpv4Literal(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.isEmpty() || parts.size > 4) return null
        val values = LongArray(parts.size)
        for (i in parts.indices) {
            val part = parts[i]
            if (part.isEmpty()) return null
            val parsed = when {
                part.startsWith("0x") -> {
                    val rawDigits = part.substring(2)
                    if (rawDigits.isEmpty() || rawDigits.any { it !in '0'..'9' && it !in 'a'..'f' }) {
                        return null
                    }
                    val digits = rawDigits.trimStart('0').ifEmpty { "0" }
                    if (digits.length > 8) return null
                    digits.toLong(16)
                }
                part.length > 1 && part.startsWith("0") -> {
                    if (part.any { it !in '0'..'7' }) return null
                    val digits = part.trimStart('0').ifEmpty { "0" }
                    if (digits.length > 11) return null
                    digits.toLong(8)
                }
                else -> {
                    if (part.any { it !in '0'..'9' }) return null
                    val digits = part.trimStart('0').ifEmpty { "0" }
                    if (digits.length > 10) return null
                    digits.toLong(10)
                }
            }
            if (i < parts.lastIndex) {
                if (parsed > 0xFFL) return null
            } else {
                val maxLast = when (parts.size) {
                    4 -> 0xFFL
                    3 -> 0xFFFFL
                    2 -> 0xFFFFFFL
                    else -> 0xFFFFFFFFL
                }
                if (parsed > maxLast) return null
            }
            values[i] = parsed
        }
        val addr = when (parts.size) {
            4 -> (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
            3 -> (values[0] shl 24) or (values[1] shl 16) or values[2]
            2 -> (values[0] shl 24) or values[1]
            else -> values[0]
        }
        return byteArrayOf(
            ((addr ushr 24) and 0xFFL).toByte(),
            ((addr ushr 16) and 0xFFL).toByte(),
            ((addr ushr 8) and 0xFFL).toByte(),
            (addr and 0xFFL).toByte(),
        )
    }

    private fun parseCanonicalIpv4(value: String): ByteArray? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
            if (part.length > 1 && part.startsWith("0")) return null
            val num = part.toInt()
            if (num > 255) return null
            out[i] = num.toByte()
        }
        return out
    }

    private fun parseIpv6Literal(address: String): ByteArray? {
        if (address.isEmpty() || address.contains('%')) return null
        val normalized = address.lowercase(Locale.ROOT)
        val halves = normalized.split("::")
        if (halves.size > 2) return null
        val hasCompression = halves.size == 2
        val leftParts = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
        val rightParts = if (hasCompression && halves[1].isNotEmpty()) halves[1].split(':') else emptyList()
        val leftGroups = parseIpv6Groups(leftParts, allowIpv4AtEnd = !hasCompression) ?: return null
        val rightGroups = parseIpv6Groups(rightParts, allowIpv4AtEnd = hasCompression) ?: return null
        val total = leftGroups.size + rightGroups.size
        val missing = if (hasCompression) {
            if (total >= 8) return null
            8 - total
        } else {
            if (total != 8) return null
            0
        }
        val groups = IntArray(8)
        var idx = 0
        for (g in leftGroups) groups[idx++] = g
        idx += missing
        for (g in rightGroups) groups[idx++] = g
        val bytes = ByteArray(16)
        for (i in 0 until 8) {
            bytes[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
            bytes[i * 2 + 1] = (groups[i] and 0xFF).toByte()
        }
        return bytes
    }

    private fun parseIpv6Groups(tokens: List<String>, allowIpv4AtEnd: Boolean): List<Int>? {
        val out = ArrayList<Int>(tokens.size + 1)
        for (i in tokens.indices) {
            val token = tokens[i]
            if (token.isEmpty()) return null
            if (token.contains('.')) {
                if (!allowIpv4AtEnd || i != tokens.lastIndex) return null
                val v4 = parseCanonicalIpv4(token) ?: return null
                out.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                out.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
            } else {
                if (token.length > 4 || token.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
                out.add(token.toInt(16))
            }
        }
        return out
    }

    /**
     * Reabre o envelope JSON com a chave pública em SPKI Base64 e aplica exatamente a mesma conferência
     * estrutural, criptográfica e temporal do `UpdateVerifier` do app.
     */
    fun verifyEnvelope(
        envelope: String,
        expectedPackageName: String,
        publicKeyBase64: String,
        nowMs: Long,
    ): UpdateManifestPayload {
        val publicKey = parsePublicKey(publicKeyBase64)
        require(envelope.toByteArray(Charsets.UTF_8).size <= MAX_ENVELOPE_BYTES && nowMs >= 0L) {
            "Envelope do manifesto excede o limite ou relógio inválido."
        }
        val clean = envelope.removePrefix("\uFEFF")
        val outer = SimpleJson.parseObject(clean)
        require(outer.keys == EXPECTED_OUTER_KEYS) {
            "Envelope do manifesto deve conter exatamente 'payload' e 'signature'."
        }
        val payloadBytes = decodeBase64Strict(outer.strictString("payload"), "payload", "manifesto")
        val signatureBytes = decodeBase64Strict(outer.strictString("signature"), "signature", "manifesto")
        require(payloadBytes.size in 1..MAX_PAYLOAD_BYTES && signatureBytes.size in MIN_SIGNATURE_BYTES..MAX_SIGNATURE_BYTES) {
            "Tamanho de payload ou assinatura inválido."
        }
        // A malformed DER signature throws SignatureException instead of returning false;
        // both mean "not signed by our key", like the app's UpdateVerifier.
        require(verifySignatureBytes(payloadBytes, signatureBytes, publicKey)) {
            "Assinatura ECDSA do manifesto não confere com a chave pública."
        }

        val data = SimpleJson.parseObject(decodeStrictUtf8(payloadBytes, "manifesto"))
        require(data.keys == EXPECTED_PAYLOAD_KEYS) {
            "Campos do payload do manifesto não correspondem ao contrato esperado."
        }
        val pkg = data.strictString("packageName")
        require(pkg == expectedPackageName) { "packageName do manifesto não confere." }

        val versionCodeLong = data.strictLong("versionCode")
        require(versionCodeLong in 1L..Int.MAX_VALUE.toLong()) { "versionCode inválido no manifesto." }
        val versionCode = versionCodeLong.toInt()

        val versionName = data.strictString("versionName")
        require(VERSION_NAME_REGEX.matches(versionName)) { "versionName inválido no manifesto." }

        val issuedAt = data.strictLong("issuedAt")
        val expiresAt = data.strictLong("expiresAt")
        require(
            issuedAt > 0L &&
                expiresAt > issuedAt &&
                expiresAt - issuedAt <= MAX_VALIDITY_MS,
        ) { "Janela de validade do manifesto inválida (máximo $MAX_VALIDITY_DAYS dias)." }
        require(issuedAt <= nowMs && expiresAt > nowMs) {
            "Manifesto fora da janela de validade para o instante atual."
        }

        val downloadUrl = data.strictString("downloadUrl")
        validateSecureHttpsUri(downloadUrl)

        val sha256 = data.strictString("sha256")
        require(SHA256_REGEX.matches(sha256)) { "SHA-256 inválido no manifesto." }

        return UpdateManifestPayload(
            packageName = pkg,
            versionCode = versionCode,
            versionName = versionName,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
            downloadUrl = downloadUrl,
            sha256 = sha256,
        )
    }

    /**
     * Valida a assinatura ECDSA de um manifesto de referência (`--anterior` ou `--canal`) sem impor
     * janela de validade temporal (um manifesto anterior publicado há meses pode já ter expirado).
     */
    internal fun verifyReferenceSignature(
        envelope: String,
        publicKey: ECPublicKey,
        titleLabel: String,
    ) {
        require(envelope.toByteArray(Charsets.UTF_8).size <= MAX_ENVELOPE_BYTES) {
            "Envelope do $titleLabel excede o tamanho máximo permitido."
        }
        val clean = envelope.removePrefix("\uFEFF")
        val outer = SimpleJson.parseObject(clean)
        require(outer.keys == EXPECTED_OUTER_KEYS) {
            "Envelope do $titleLabel deve conter exatamente 'payload' e 'signature'."
        }
        val payloadBytes = decodeBase64Strict(outer.strictString("payload"), "payload", titleLabel)
        val signatureBytes = decodeBase64Strict(outer.strictString("signature"), "signature", titleLabel)
        require(payloadBytes.size in 1..MAX_PAYLOAD_BYTES && signatureBytes.size in MIN_SIGNATURE_BYTES..MAX_SIGNATURE_BYTES) {
            "Tamanho de payload ou assinatura inválido no $titleLabel."
        }
        require(verifySignatureBytes(payloadBytes, signatureBytes, publicKey)) {
            "Assinatura ECDSA do $titleLabel não confere com a chave pública."
        }
    }

    private fun decodeBase64Strict(value: String, field: String, label: String): ByteArray = try {
        decodeCanonicalBase64(value)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("Campo '$field' em Base64 inválido no $label.")
    }

    internal fun decodeCanonicalBase64(value: String): ByteArray {
        require(value.isNotEmpty() && value.length % 4 == 0)
        require(value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' })
        val decoded = Base64.getDecoder().decode(value)
        require(Base64.getEncoder().encodeToString(decoded) == value)
        return decoded
    }

    private fun verifySignatureBytes(
        payloadBytes: ByteArray,
        signatureBytes: ByteArray,
        publicKey: ECPublicKey,
    ): Boolean = try {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(payloadBytes)
            verify(signatureBytes)
        }
    } catch (_: java.security.SignatureException) {
        false
    }

    /** Lê o `versionCode` de um manifesto anterior já publicado (para impedir publicar versão menor ou igual). */
    fun readVersionCodeFromManifest(envelope: String, expectedPackageName: String? = null): Int {
        val data = readPayloadFromManifest(envelope, expectedPackageName, "Manifesto anterior", "manifesto anterior")
        return readStrictVersionCode(data, "manifesto anterior")
    }

    /** Lê `versionCode` e `issuedAt` de um manifesto anterior já publicado. */
    internal fun readPreviousManifest(envelope: String, expectedPackageName: String? = null): Pair<Int, Long> {
        val data = readPayloadFromManifest(envelope, expectedPackageName, "Manifesto anterior", "manifesto anterior")
        return readStrictVersionCode(data, "manifesto anterior") to readStrictIssuedAt(data, "manifesto anterior")
    }

    /** Lê o `issuedAt` do manifesto que está no canal (confere pacote e não compara `versionCode`). */
    fun readIssuedAtFromManifest(envelope: String, expectedPackageName: String? = null): Long {
        val data = readPayloadFromManifest(envelope, expectedPackageName, "Manifesto do canal", "manifesto do canal")
        return readStrictIssuedAt(data, "manifesto do canal")
    }

    private fun readPayloadFromManifest(
        envelope: String,
        expectedPackageName: String?,
        titleLabel: String,
        lowerLabel: String,
    ): Map<String, Any?> {
        require(envelope.toByteArray(Charsets.UTF_8).size <= MAX_ENVELOPE_BYTES) {
            "$titleLabel excede o tamanho máximo permitido."
        }
        val clean = envelope.removePrefix("\uFEFF")
        val outer = SimpleJson.parseObject(clean)
        require(outer.keys == EXPECTED_OUTER_KEYS) {
            "$titleLabel não está no formato esperado ('payload' e 'signature')."
        }
        val payloadBytes = decodeBase64Strict(outer.strictString("payload"), "payload", lowerLabel)
        require(payloadBytes.size in 1..MAX_PAYLOAD_BYTES) {
            "Payload do $lowerLabel inválido."
        }
        val data = SimpleJson.parseObject(decodeStrictUtf8(payloadBytes, lowerLabel))
        if (expectedPackageName != null) {
            val manifestPackage = data.strictString("packageName")
            require(manifestPackage == expectedPackageName) {
                "$titleLabel é de outro aplicativo ($manifestPackage)."
            }
        }
        return data
    }

    private fun readStrictVersionCode(data: Map<String, Any?>, lowerLabel: String): Int {
        val versionCodeLong = data.strictLong("versionCode")
        require(versionCodeLong in 1L..Int.MAX_VALUE.toLong()) {
            "versionCode inválido no $lowerLabel."
        }
        return versionCodeLong.toInt()
    }

    private fun readStrictIssuedAt(data: Map<String, Any?>, lowerLabel: String): Long {
        val issuedAt = data.strictLong("issuedAt")
        require(issuedAt > 0L) {
            "issuedAt inválido no $lowerLabel."
        }
        return issuedAt
    }
}

/**
 * Gera, assina (`SHA256withECDSA`) e auto-confere o `manifest.json` de atualização
 * usando `output-metadata.json` do Android Gradle Plugin, o APK release e a chave privada do cofre.
 */
class UpdateManifestPublisher(
    private val vault: UpdateKeyVault,
    private val clock: () -> Instant = Instant::now,
) {
    fun readOutputMetadata(metadataFile: File, apkFile: File): ApkMetadata {
        require(apkFile.isFile) { "Arquivo APK não encontrado: ${apkFile.path}" }
        require(metadataFile.isFile) {
            "Arquivo output-metadata.json não encontrado: ${metadataFile.path}"
        }
        val apkParent = apkFile.toPath().toRealPath().parent
        val metadataParent = metadataFile.toPath().toRealPath().parent
        require(apkParent != null && metadataParent != null && Files.isSameFile(apkParent, metadataParent)) {
            "O arquivo output-metadata.json (${metadataFile.path}) precisa estar na mesma pasta do APK (${apkFile.path})."
        }

        val metadataPath = metadataFile.toPath()
        require(Files.size(metadataPath) <= MAX_METADATA_BYTES) {
            "Arquivo output-metadata.json excede o tamanho máximo permitido (256 KB)."
        }
        val raw = decodeStrictUtf8(Files.readAllBytes(metadataPath), "output-metadata.json", subject = "Arquivo")
            .trimStart('\uFEFF')
        val root = try {
            SimpleJson.parseObject(raw)
        } catch (e: Exception) {
            throw IllegalArgumentException("Arquivo output-metadata.json inválido.", e)
        }

        val applicationId = root.strictString("applicationId")
        require(applicationId.isNotBlank()) { "applicationId vazio em output-metadata.json." }

        val elementsRaw = root["elements"] as? List<*>
            ?: throw IllegalArgumentException("Campo 'elements' ausente ou inválido em output-metadata.json.")
        require(elementsRaw.isNotEmpty()) { "Lista 'elements' vazia em output-metadata.json." }

        val elements = elementsRaw.map { item ->
            @Suppress("UNCHECKED_CAST")
            item as? Map<String, Any?>
                ?: throw IllegalArgumentException("Elemento inválido em 'elements' de output-metadata.json.")
        }

        val chosen = if (elements.size == 1) {
            val single = elements.single()
            val declaredOutputFile = single["outputFile"] as? String
            require(!declaredOutputFile.isNullOrBlank()) {
                "Campo 'outputFile' ausente ou inválido em output-metadata.json."
            }
            require(declaredOutputFile == apkFile.name) {
                "O arquivo output-metadata.json é do APK '$declaredOutputFile', mas o APK informado é '${apkFile.name}'."
            }
            single
        } else {
            val matches = elements.filter { (it["outputFile"] as? String) == apkFile.name }
            require(matches.size == 1) {
                if (matches.isEmpty()) {
                    "Nenhum elemento em output-metadata.json corresponde ao APK '${apkFile.name}'."
                } else {
                    "output-metadata.json possui mais de um elemento com outputFile '${apkFile.name}'."
                }
            }
            matches.single()
        }

        val versionCodeLong = chosen.strictLong("versionCode")
        require(versionCodeLong in 1L..Int.MAX_VALUE.toLong()) {
            "versionCode inválido em output-metadata.json."
        }
        val versionName = chosen.strictString("versionName")
        require(UpdateManifestValidator.VERSION_NAME_REGEX.matches(versionName)) {
            "versionName inválido em output-metadata.json: '$versionName'."
        }

        return ApkMetadata(
            applicationId = applicationId,
            versionCode = versionCodeLong.toInt(),
            versionName = versionName,
        )
    }

    fun computeFileSha256(apkFile: File): String {
        require(apkFile.isFile) { "Arquivo APK não encontrado: ${apkFile.path}" }
        val size = apkFile.length()
        require(size > 0L) { "Arquivo APK está vazio: ${apkFile.path}" }
        require(size <= MAX_APK_BYTES) { "Arquivo APK ultrapassa o limite de 150 MB suportado pelo app." }

        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(apkFile).use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toLowerHex()
    }

    fun publish(request: UpdateManifestRequest): PublishedManifest {
        val previousFile = request.previousManifestFile
        val channelFile = request.channelManifestFile
        val hasReference = previousFile != null || channelFile != null
        require(!(request.firstPublication && hasReference)) {
            "A opção --primeira não pode ser combinada com --anterior nem com --canal."
        }
        require(hasReference || request.firstPublication) {
            "Informe --anterior <manifest.json> (publicação normal), --canal <manifest.json> (retirada de versão) " +
                "ou --primeira (apenas na primeira publicação do canal)."
        }

        require(request.validityDays in MIN_VALIDITY_DAYS..UpdateManifestValidator.MAX_VALIDITY_DAYS) {
            "Validade em dias deve ficar entre $MIN_VALIDITY_DAYS e ${UpdateManifestValidator.MAX_VALIDITY_DAYS} " +
                "(issuedAt recua 24h para tolerar relógios atrasados)."
        }
        UpdateManifestValidator.validateSecureHttpsUri(request.downloadUrl)

        val expectedPackageName = request.expectedPackageName
        if (expectedPackageName != null) {
            require(expectedPackageName.isNotBlank()) {
                "O pacote esperado não pode estar em branco."
            }
        }

        val metadata = readOutputMetadata(request.metadataFile, request.apkFile)
        if (expectedPackageName != null) {
            require(metadata.applicationId == expectedPackageName) {
                "O arquivo output-metadata.json é de outro aplicativo ('${metadata.applicationId}'), mas o esperado é '$expectedPackageName'."
            }
        }

        val nowMs = clock().toEpochMilli()
        require(nowMs > UpdateManifestValidator.DAY_MS) { "Relógio do sistema inválido." }
        val issuedAt = nowMs - UpdateManifestValidator.DAY_MS
        val expiresAt = issuedAt + request.validityDays.toLong() * UpdateManifestValidator.DAY_MS

        var previousText: String? = null
        if (previousFile != null) {
            require(previousFile.isFile) {
                "Manifesto anterior não encontrado: ${previousFile.path}"
            }
            require(Files.size(previousFile.toPath()) <= UpdateManifestValidator.MAX_ENVELOPE_BYTES.toLong()) {
                "Manifesto anterior excede o tamanho máximo permitido."
            }
            val loadedPrevious = decodeStrictUtf8(
                Files.readAllBytes(previousFile.toPath()),
                "manifesto anterior",
                subject = "Arquivo",
            )
            val (previousVersionCode, previousIssuedAt) = UpdateManifestValidator.readPreviousManifest(
                envelope = loadedPrevious,
                expectedPackageName = metadata.applicationId,
            )
            require(metadata.versionCode > previousVersionCode) {
                "A versão nova (${metadata.versionCode}) precisa ser maior que a do manifesto anterior ($previousVersionCode)."
            }
            requireNewerIssuedAt(issuedAt, previousIssuedAt, "manifesto anterior")
            previousText = loadedPrevious
        }

        var channelText: String? = null
        if (channelFile != null) {
            require(channelFile.isFile) {
                "Manifesto do canal não encontrado: ${channelFile.path}"
            }
            require(Files.size(channelFile.toPath()) <= UpdateManifestValidator.MAX_ENVELOPE_BYTES.toLong()) {
                "Manifesto do canal excede o tamanho máximo permitido."
            }
            val loadedChannel = decodeStrictUtf8(
                Files.readAllBytes(channelFile.toPath()),
                "manifesto do canal",
                subject = "Arquivo",
            )
            val channelIssuedAt = UpdateManifestValidator.readIssuedAtFromManifest(
                envelope = loadedChannel,
                expectedPackageName = metadata.applicationId,
            )
            requireNewerIssuedAt(issuedAt, channelIssuedAt, "manifesto do canal")
            channelText = loadedChannel
        }

        val sha256 = computeFileSha256(request.apkFile)

        val expectedPayload = UpdateManifestPayload(
            packageName = metadata.applicationId,
            versionCode = metadata.versionCode,
            versionName = metadata.versionName,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
            downloadUrl = request.downloadUrl,
            sha256 = sha256,
        )

        val privateKey = vault.loadPrivateKey()
        val publicKey = vault.loadPublicKey(privateKey)
        val publicKeyBase64 = Base64.getEncoder().encodeToString(publicKey.encoded)

        val expectedPublicKey = request.expectedPublicKeyBase64?.trim()
        if (expectedPublicKey != null) {
            require(expectedPublicKey == publicKeyBase64) {
                "A chave pública informada em --chave-publica é diferente da chave pública desta pasta (${UpdateKeyVault.PUBLIC_KEY_FILE})."
            }
        }

        if (previousText != null) {
            UpdateManifestValidator.verifyReferenceSignature(
                envelope = previousText,
                publicKey = publicKey,
                titleLabel = "manifesto anterior",
            )
        }
        if (channelText != null) {
            UpdateManifestValidator.verifyReferenceSignature(
                envelope = channelText,
                publicKey = publicKey,
                titleLabel = "manifesto do canal",
            )
        }

        val payloadJson = serializePayload(expectedPayload)
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
        val signatureBytes = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(payloadBytes)
            sign()
        }

        val encoder = Base64.getEncoder()
        val envelopeJson = buildString {
            append("{\"payload\":")
            append(SimpleJson.escapeString(encoder.encodeToString(payloadBytes)))
            append(",\"signature\":")
            append(SimpleJson.escapeString(encoder.encodeToString(signatureBytes)))
            append('}')
        }

        // Auto-conferência em memória antes de tocar no disco.
        val memoryVerified = UpdateManifestValidator.verifyEnvelope(
            envelope = envelopeJson,
            expectedPackageName = metadata.applicationId,
            publicKeyBase64 = publicKeyBase64,
            nowMs = nowMs,
        )
        check(memoryVerified == expectedPayload) {
            "Falha na auto-conferência do manifesto gerado."
        }

        val targetPath = request.outputFile.toPath()
        val parentPath = request.outputFile.absoluteFile.parentFile?.toPath()
            ?: throw IllegalArgumentException("Caminho de saída inválido: ${request.outputFile.path}")
        Files.createDirectories(parentPath)

        // Grava em temporário com fsync (`force(true)`), reabre do disco e auto-confere com a pública antes de substituir `--saida`.
        val tempPath = Files.createTempFile(parentPath, "manifest-", ".tmp")
        try {
            val envelopeBytes = envelopeJson.toByteArray(Charsets.UTF_8)
            FileChannel.open(
                tempPath,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { ch ->
                val buffer = ByteBuffer.wrap(envelopeBytes)
                while (buffer.hasRemaining()) {
                    ch.write(buffer)
                }
                ch.force(true)
            }
            val reopenedTemp = decodeStrictUtf8(
                Files.readAllBytes(tempPath),
                "temporário do manifesto",
                subject = "Arquivo",
            )
            val verifiedTemp = UpdateManifestValidator.verifyEnvelope(
                envelope = reopenedTemp,
                expectedPackageName = metadata.applicationId,
                publicKeyBase64 = publicKeyBase64,
                nowMs = nowMs,
            )
            check(verifiedTemp == expectedPayload) {
                "Falha na auto-conferência ao reabrir o arquivo temporário."
            }
            moveManifestAtomically(tempPath, targetPath)
        } finally {
            Files.deleteIfExists(tempPath)
        }

        // Reabre o arquivo final gravado e confirma novamente com a chave pública.
        val finalContent = decodeStrictUtf8(
            Files.readAllBytes(targetPath),
            "manifesto final",
            subject = "Arquivo",
        )
        val finalVerified = UpdateManifestValidator.verifyEnvelope(
            envelope = finalContent,
            expectedPackageName = metadata.applicationId,
            publicKeyBase64 = publicKeyBase64,
            nowMs = nowMs,
        )
        check(finalVerified == expectedPayload) {
            "Falha na auto-conferência do manifesto final em ${request.outputFile.path}."
        }

        return PublishedManifest(
            payload = finalVerified,
            publicKeyBase64 = publicKeyBase64,
            outputFile = request.outputFile,
        )
    }

    private fun requireNewerIssuedAt(newIssuedAt: Long, referenceIssuedAt: Long, referenceLabel: String) {
        require(newIssuedAt > referenceIssuedAt) {
            "O carimbo (issuedAt) do manifesto novo (${formatIssuedAt(newIssuedAt)}) precisa ser maior que o do " +
                "$referenceLabel (${formatIssuedAt(referenceIssuedAt)}). " +
                "Causa provável: relógio do computador atrasado ou manifesto assinado antes de outro que já foi ao ar."
        }
    }

    private fun formatIssuedAt(epochMs: Long): String {
        val instant = Instant.ofEpochMilli(epochMs)
        val br = BR_DATE_TIME.format(instant.atZone(ActivationIssuer.BUSINESS_ZONE))
        return "$br Brasília / $instant"
    }

    private fun serializePayload(payload: UpdateManifestPayload): String = buildString {
        append("{\"packageName\":")
        append(SimpleJson.escapeString(payload.packageName))
        append(",\"versionCode\":")
        append(payload.versionCode)
        append(",\"versionName\":")
        append(SimpleJson.escapeString(payload.versionName))
        append(",\"issuedAt\":")
        append(payload.issuedAt)
        append(",\"expiresAt\":")
        append(payload.expiresAt)
        append(",\"downloadUrl\":")
        append(SimpleJson.escapeString(payload.downloadUrl))
        append(",\"sha256\":")
        append(SimpleJson.escapeString(payload.sha256))
        append('}')
    }

    companion object {
        const val SALAO_PACKAGE_NAME = "com.salaoemdia.app"
        const val DEFAULT_VALIDITY_DAYS = 120
        const val MIN_VALIDITY_DAYS = 2
        const val MAX_METADATA_BYTES = 256L * 1024L
        const val MAX_APK_BYTES = 150L * 1024L * 1024L
        private val BR_DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss", Locale.ROOT)
    }
}

internal fun decodeStrictUtf8(
    bytes: ByteArray,
    label: String,
    subject: String = "Payload do",
): String = try {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
} catch (error: CharacterCodingException) {
    throw IllegalArgumentException("$subject $label não é UTF-8 válido.", error)
}

internal fun moveManifestAtomically(
    source: Path,
    target: Path,
    move: (Path, Path, Array<out StandardCopyOption>) -> Unit = { from, to, options ->
        Files.move(from, to, *options)
    },
) {
    try {
        move(source, target, arrayOf(StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE))
    } catch (_: AtomicMoveNotSupportedException) {
        move(source, target, arrayOf(StandardCopyOption.REPLACE_EXISTING))
    }
}

private fun Map<String, Any?>.strictString(key: String): String =
    (this[key] as? String) ?: throw IllegalArgumentException("Campo '$key' ausente ou não é texto.")

private fun Map<String, Any?>.strictLong(key: String): Long = when (val value = this[key]) {
    is Int -> value.toLong()
    is Long -> value
    else -> throw IllegalArgumentException("Campo '$key' ausente ou não é inteiro.")
}

private fun ByteArray.toLowerHex(): String {
    val digits = "0123456789abcdef"
    val chars = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        chars[i * 2] = digits[v ushr 4]
        chars[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(chars)
}
