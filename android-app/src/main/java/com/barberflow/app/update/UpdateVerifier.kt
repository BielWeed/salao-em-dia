package com.barberflow.app.update

import java.net.URI
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.json.JSONObject

/** Public configuration independent of commercial/license signing material. */
class UpdateConfiguration(val manifestUrl: String, val publicKey: String) {
    val origin: URI = secureUri(manifestUrl)
    val verificationKey: ECPublicKey
    init {
        verificationKey = try {
            require(publicKey.length in 1..1024)
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKey))) as ECPublicKey
            val curve = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
            require(key.params.curve == curve.curve && key.params.generator == curve.generator && key.params.order == curve.order && key.params.cofactor == curve.cofactor)
            key
        } catch (_: Exception) { throw IllegalArgumentException("Invalid update public key") }
    }
    companion object {
        fun secureUri(value: String): URI = try {
            require(value.length in 1..2048 && value.none { it.isWhitespace() || it.code < 32 })
            URI(value).also {
                require(it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null && it.fragment == null && it.port in listOf(-1, 443))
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
        require(envelope.toByteArray(Charsets.UTF_8).size <= MAX_BYTES && currentVersion > 0 && now >= 0)
        val outer = JSONObject(envelope)
        require(outer.keys().asSequence().toSet() == setOf("payload", "signature"))
        val bytes = Base64.getDecoder().decode(outer.strictString("payload"))
        val signature = Base64.getDecoder().decode(outer.strictString("signature"))
        require(bytes.size in 1..8192 && signature.size in 8..72)
        require(Signature.getInstance("SHA256withECDSA").run { initVerify(config.verificationKey); update(bytes); verify(signature) })
        val data = JSONObject(bytes.toString(Charsets.UTF_8))
        require(data.keys().asSequence().toSet() == setOf("packageName", "versionCode", "versionName", "issuedAt", "expiresAt", "downloadUrl", "sha256"))
        require(data.strictString("packageName") == packageName)
        val version = data.strictLong("versionCode").also { require(it in 1..Int.MAX_VALUE.toLong()) }.toInt()
        val name = data.strictString("versionName").also { require(Regex("[0-9A-Za-z][0-9A-Za-z.+_-]{0,39}").matches(it)) }
        val issued = data.strictLong("issuedAt")
        val expires = data.strictLong("expiresAt")
        require(issued >= 0 && expires > issued && expires - issued <= MAX_VALIDITY_MS)
        val url = data.strictString("downloadUrl")
        UpdateConfiguration.secureUri(url)
        val sha = data.strictString("sha256").also { require(Regex("[a-f0-9]{64}").matches(it)) }
        if (issued > now || expires <= now) {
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
    }
}

private fun JSONObject.strictString(key: String): String = (get(key) as? String) ?: throw IllegalArgumentException("Invalid string")
private fun JSONObject.strictLong(key: String): Long = when (val value = get(key)) {
    is Int -> value.toLong()
    is Long -> value
    else -> throw IllegalArgumentException("Invalid integer")
}
