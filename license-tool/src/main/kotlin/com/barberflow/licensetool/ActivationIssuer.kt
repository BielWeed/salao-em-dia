package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.security.AlgorithmParameters
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * Emite códigos de ativação vitalícios, de teste grátis e pagos com prazo (tokens ES256 compactos)
 * compatíveis com o LicenseVerifier do aplicativo Android.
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
     * Gera o token compacto vitalício `header.claims.signature` e devolve o `issuedAt` exato assinado
     * (evita ler o relógio duas vezes ao gravar o `registro.csv`).
     */
    fun issueLifetime(deviceId: UUID): LifetimeActivation {
        val issuedAt = clock()
        val token = sign(
            deviceId = deviceId,
            plan = "lifetime",
            status = "active",
            issuedAt = issuedAt,
            expiresAt = null,
        )
        return LifetimeActivation(token = token, issuedAt = issuedAt)
    }

    /**
     * Gera o token compacto `header.claims.signature` (Base64URL sem padding e assinatura JOSE r||s
     * de 64 bytes) preso ao `deviceId` informado.
     */
    fun issue(deviceId: UUID): String = issueLifetime(deviceId).token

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

    /**
     * Gera o código PAGO com prazo (mensal/trimestral/semestral): mesmo formato e mesma chave/kid do permanente e do
     * teste, com `plan="monthly"`, `status="active"` e `expiresAt` no fim do dia (23:59:59 em America/Sao_Paulo) de
     * [months] MESES DE CALENDÁRIO depois da data-base: o maior entre hoje (em São Paulo) e a data do vencimento
     * anterior [previousValidExpiresAt], se ele ainda não venceu (renovação soma). Quem chama passa só o vencimento
     * de código PAGO do mesmo aparelho (nunca a sobra de teste) e `null` para "contar de hoje". [months] só vale 1, 3 ou 6
     * (exceto para [DeviceCode.REVIEW_DEVICE_ID], que aceita de 1 a [REVIEW_MONTHS] meses sem soma de vencimento anterior).
     */
    fun issuePaid(deviceId: UUID, months: Int, previousValidExpiresAt: Instant? = null): PaidActivation {
        if (deviceId == DeviceCode.REVIEW_DEVICE_ID) {
            require(months in 1..REVIEW_MONTHS && previousValidExpiresAt == null) {
                "O código do revisor deve ter entre 1 e $REVIEW_MONTHS meses e sem soma de vencimento anterior."
            }
        } else {
            require(months in ALLOWED_PAID_MONTHS) { "A duração do plano pago deve ser 1, 3 ou 6 meses." }
        }
        val issuedAt = clock()
        val expiresAt = paidExpiresAt(issuedAt, months, previousValidExpiresAt)
        val token = sign(
            deviceId = deviceId,
            plan = "monthly",
            status = "active",
            issuedAt = issuedAt,
            expiresAt = expiresAt,
        )
        return PaidActivation(token = token, issuedAt = issuedAt, expiresAt = expiresAt)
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

        /** Durações aceitas no plano pago: mensal, trimestral e semestral. */
        val ALLOWED_PAID_MONTHS: Set<Int> = setOf(1, 3, 6)

        /** Duração do código do revisor do Google Play (12 meses, sem soma de vencimento anterior). */
        const val REVIEW_MONTHS = 12

        /** Fuso do negócio: o "dia" do teste, o vencimento do plano pago e o aviso de teste repetido contam neste fuso. */
        val BUSINESS_ZONE: ZoneId = ZoneId.of("America/Sao_Paulo")
    }
}

/** Fim do dia (23:59:59, fuso do negócio) da data local [date]: a mesma função para o teste e para o plano pago. */
internal fun endOfBusinessDay(date: LocalDate, zone: ZoneId = ActivationIssuer.BUSINESS_ZONE): Instant =
    date.atTime(LocalTime.of(23, 59, 59)).atZone(zone).toInstant()

/** Fim do dia (23:59:59, fuso do negócio) de [days] dias depois do dia em que [issuedAt] cai nesse fuso. */
internal fun trialExpiresAt(issuedAt: Instant, days: Int, zone: ZoneId = ActivationIssuer.BUSINESS_ZONE): Instant =
    endOfBusinessDay(issuedAt.atZone(zone).toLocalDate().plusDays(days.toLong()), zone)

/**
 * Fim do dia (23:59:59, fuso do negócio) de [months] meses de calendário depois da data-base: o maior entre o dia de
 * [issuedAt] nesse fuso e a data local de [previousValidExpiresAt] (só conta se ainda não venceu em [issuedAt]; no
 * instante exato do vencimento o app já recusa o código, então já está vencido). Dia 31 em mês curto vira o último
 * dia do mês (comportamento de [LocalDate.plusMonths]).
 */
internal fun paidExpiresAt(
    issuedAt: Instant,
    months: Int,
    previousValidExpiresAt: Instant? = null,
    zone: ZoneId = ActivationIssuer.BUSINESS_ZONE,
): Instant {
    val today = issuedAt.atZone(zone).toLocalDate()
    val base = if (previousValidExpiresAt != null && previousValidExpiresAt.isAfter(issuedAt)) {
        maxOf(today, previousValidExpiresAt.atZone(zone).toLocalDate())
    } else {
        today
    }
    return endOfBusinessDay(base.plusMonths(months.toLong()), zone)
}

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

data class LifetimeActivation(val token: String, val issuedAt: Instant)

data class TrialActivation(val token: String, val issuedAt: Instant, val expiresAt: Instant)

data class PaidActivation(val token: String, val issuedAt: Instant, val expiresAt: Instant)
