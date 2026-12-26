package com.barberflow.licensetool

import java.io.File
import java.io.FileInputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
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
            X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64)),
        ) as ECPublicKey
        requireP256(key.params)
        key
    } catch (_: Exception) {
        throw IllegalArgumentException("Chave pública de atualização inválida (esperado X.509 SPKI Base64 EC P-256).")
    }

    fun validateSecureHttpsUri(value: String): URI = try {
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
        val payloadBytes = Base64.getDecoder().decode(outer.strictString("payload"))
        val signatureBytes = Base64.getDecoder().decode(outer.strictString("signature"))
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
            issuedAt >= 0L &&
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
        val payloadBytes = Base64.getDecoder().decode(outer.strictString("payload"))
        val signatureBytes = Base64.getDecoder().decode(outer.strictString("signature"))
        require(payloadBytes.size in 1..MAX_PAYLOAD_BYTES && signatureBytes.size in MIN_SIGNATURE_BYTES..MAX_SIGNATURE_BYTES) {
            "Tamanho de payload ou assinatura inválido no $titleLabel."
        }
        require(verifySignatureBytes(payloadBytes, signatureBytes, publicKey)) {
            "Assinatura ECDSA do $titleLabel não confere com a chave pública."
        }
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
        val clean = envelope.trimStart('\uFEFF')
        require(clean.toByteArray(Charsets.UTF_8).size <= MAX_ENVELOPE_BYTES) {
            "$titleLabel excede o tamanho máximo permitido."
        }
        val outer = SimpleJson.parseObject(clean)
        require(outer.keys == EXPECTED_OUTER_KEYS) {
            "$titleLabel não está no formato esperado ('payload' e 'signature')."
        }
        val payloadBytes = Base64.getDecoder().decode(outer.strictString("payload"))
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
        val raw = Files.readString(metadataPath, Charsets.UTF_8).trimStart('\uFEFF')
        val root = try {
            SimpleJson.parseObject(raw)
        } catch (e: Exception) {
            throw IllegalArgumentException("Arquivo output-metadata.json inválido: ${e.message}", e)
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

        val metadata = readOutputMetadata(request.metadataFile, request.apkFile)

        val nowMs = clock().toEpochMilli()
        require(nowMs >= UpdateManifestValidator.DAY_MS) { "Relógio do sistema inválido." }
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
            val loadedPrevious = Files.readString(previousFile.toPath(), Charsets.UTF_8)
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
            val loadedChannel = Files.readString(channelFile.toPath(), Charsets.UTF_8)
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

        // Grava em temporário, reabre do disco e auto-confere com a pública antes de substituir `--saida`.
        val tempPath = Files.createTempFile(parentPath, "manifest-", ".tmp")
        try {
            Files.writeString(tempPath, envelopeJson, Charsets.UTF_8)
            val reopenedTemp = Files.readString(tempPath, Charsets.UTF_8)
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
        val finalContent = Files.readString(targetPath, Charsets.UTF_8)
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
        const val DEFAULT_VALIDITY_DAYS = 120
        const val MIN_VALIDITY_DAYS = 2
        const val MAX_METADATA_BYTES = 256L * 1024L
        const val MAX_APK_BYTES = 150L * 1024L * 1024L
        private val BR_DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss", Locale.ROOT)
    }
}

private fun decodeStrictUtf8(bytes: ByteArray, label: String): String = try {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
} catch (error: CharacterCodingException) {
    throw IllegalArgumentException("Payload do $label não é UTF-8 válido.", error)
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
