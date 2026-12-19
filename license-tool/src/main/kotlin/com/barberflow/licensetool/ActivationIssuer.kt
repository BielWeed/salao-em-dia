package com.barberflow.licensetool

import java.security.AlgorithmParameters
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * Emite códigos de ativação vitalícios e de teste grátis (tokens ES256 compactos) compatíveis com o
 * LicenseVerifier do aplicativo Android.
 */
class ActivationIssuer(
    private val kid: String,
    private val privateKey: ECPrivateKey,
    private val clock: () -> Instant = Instant::now,
    private val ids: () -> UUID = UUID::randomUUID,
) {
    init {
        require(kid.isNotBlank() && kid.length <= 128 && kid.none { it.code < 0x20 }) {
            "Identificador da chave (kid) inválido."
        }
        requireP256(privateKey.params)
    }

    /**
     * Gera o token compacto `header.claims.signature` (Base64URL sem padding e assinatura JOSE r||s
     * de 64 bytes) preso ao `deviceId` informado.
     */
    fun issue(deviceId: UUID): String = sign(
        deviceId = deviceId,
        plan = "lifetime",
        status = "active",
        issuedAt = clock(),
        expiresAt = null,
    )

    /**
     * Gera o código de TESTE grátis: mesmo formato e mesma chave/kid do permanente, com `plan="trial"`,
     * `status="trialing"` e `expiresAt` no fim do dia (23:59:59 em America/Sao_Paulo) de [days] dias depois
     * do dia da emissão, para o robô não parar no meio de um dia. [days] só vale de 1 a 30.
     */
    fun issueTrial(deviceId: UUID, days: Int = DEFAULT_TRIAL_DAYS): TrialActivation {
        require(days in MIN_TRIAL_DAYS..MAX_TRIAL_DAYS) {
            "A duração do teste grátis deve ficar entre $MIN_TRIAL_DAYS e $MAX_TRIAL_DAYS dias."
        }
        val issuedAt = clock()
        val expiresAt = trialExpiresAt(issuedAt, days)
        val token = sign(
            deviceId = deviceId,
            plan = "trial",
            status = "trialing",
            issuedAt = issuedAt,
            expiresAt = expiresAt,
        )
        return TrialActivation(token = token, issuedAt = issuedAt, expiresAt = expiresAt)
    }

    private fun sign(
        deviceId: UUID,
        plan: String,
        status: String,
        issuedAt: Instant,
        expiresAt: Instant?,
    ): String {
        val licenseId = ids().toString().lowercase(Locale.ROOT)
        val deviceText = deviceId.toString().lowercase(Locale.ROOT)

        val headerJson = """{"alg":"ES256","typ":"JWT","kid":"${jsonEscape(kid)}"}"""
        val claimsJson = buildString {
            append("{\"version\":1")
            append(",\"licenseId\":\"").append(licenseId).append('"')
            append(",\"businessId\":\"").append(deviceText).append('"')
            append(",\"deviceId\":\"").append(deviceText).append('"')
            append(",\"plan\":\"").append(plan).append('"')
            append(",\"status\":\"").append(status).append('"')
            append(",\"issuedAt\":\"").append(issuedAt.toString()).append('"')
            if (expiresAt == null) {
                append(",\"expiresAt\":null}")
            } else {
                append(",\"expiresAt\":\"").append(expiresAt.toString()).append("\"}")
            }
        }

        val encoder = Base64.getUrlEncoder().withoutPadding()
        val encodedHeader = encoder.encodeToString(headerJson.toByteArray(Charsets.UTF_8))
        val encodedClaims = encoder.encodeToString(claimsJson.toByteArray(Charsets.UTF_8))
        val signingInput = "$encodedHeader.$encodedClaims"

        // ES256 (JOSE) é ECDSA P-256 + SHA-256 com a assinatura crua r||s de 64 bytes, que é
        // exatamente o formato P1363 do JDK: nada de converter DER à mão.
        val joseSignature = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initSign(privateKey)
            update(signingInput.toByteArray(Charsets.US_ASCII))
            sign()
        }
        check(joseSignature.size == 64) { "Assinatura ES256 com tamanho inesperado." }
        return "$signingInput.${encoder.encodeToString(joseSignature)}"
    }

    private fun jsonEscape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                else -> append(ch)
            }
        }
    }

    companion object {
        const val DEFAULT_TRIAL_DAYS = 7
        const val MIN_TRIAL_DAYS = 1
        const val MAX_TRIAL_DAYS = 30

        /** Fuso do negócio: o "dia" do teste e o aviso de teste repetido contam neste fuso. */
        val BUSINESS_ZONE: ZoneId = ZoneId.of("America/Sao_Paulo")
    }
}

/** Fim do dia (23:59:59, fuso do negócio) de [days] dias depois do dia em que [issuedAt] cai nesse fuso. */
internal fun trialExpiresAt(issuedAt: Instant, days: Int, zone: ZoneId = ActivationIssuer.BUSINESS_ZONE): Instant =
    issuedAt.atZone(zone).toLocalDate().plusDays(days.toLong()).atTime(LocalTime.of(23, 59, 59)).atZone(zone).toInstant()

internal fun requireP256(params: ECParameterSpec) {
    val p256 = AlgorithmParameters.getInstance("EC").apply {
        init(ECGenParameterSpec("secp256r1"))
    }.getParameterSpec(ECParameterSpec::class.java)
    require(
        params.curve == p256.curve &&
            params.generator == p256.generator &&
            params.order == p256.order &&
            params.cofactor == p256.cofactor,
    ) { "A chave precisa usar a curva EC P-256 (secp256r1)." }
}

data class TrialActivation(val token: String, val issuedAt: Instant, val expiresAt: Instant)
