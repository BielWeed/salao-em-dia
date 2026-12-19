package com.barberflow.app.activation

import com.barberflow.app.licensing.LicenseVerifier
import com.barberflow.licensetool.ActivationIssuer
import com.barberflow.licensetool.KeyVault
import java.io.File
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.json.JSONObject

/**
 * Par de chaves descartável gerado pela própria ferramenta do dono (`KeyVault`), em pasta temporária.
 * A chave de venda real nunca entra nos testes.
 */
internal class TestKeys(dir: File, val kid: String = "bf-teste-ativacao") {
    private val vault = KeyVault(dir)
    private val publicSpki: String = vault.create(kid)
    private val privateKey: ECPrivateKey = vault.load().second
    val publicKey: PublicKey = KeyFactory.getInstance("EC")
        .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicSpki)))
    val verifier = LicenseVerifier(mapOf(kid to publicKey))

    fun issuer(
        issuedAt: Instant = Instant.parse("2026-12-15T15:30:00Z"),
        kid: String = this.kid,
    ) = ActivationIssuer(kid, privateKey, clock = { issuedAt })

    /** Token assinado à mão (mesmo formato JOSE) para planos/claims que a ferramenta do dono nunca emite. */
    fun handSigned(claims: JSONObject, kid: String = this.kid): String {
        val header = JSONObject().put("alg", "ES256").put("typ", "JWT").put("kid", kid)
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val input = "${encoder.encodeToString(header.toString().toByteArray())}." +
            encoder.encodeToString(claims.toString().toByteArray())
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initSign(privateKey)
            update(input.toByteArray(Charsets.US_ASCII))
            sign()
        }
        return "$input.${encoder.encodeToString(signature)}"
    }

    fun claims(device: UUID, plan: String, status: String, expiresAt: String?): JSONObject =
        JSONObject().put("version", 1).put("licenseId", UUID.randomUUID().toString())
            .put("businessId", device.toString()).put("deviceId", device.toString())
            .put("plan", plan).put("status", status)
            .put("issuedAt", "2026-12-15T15:30:00Z")
            .put("expiresAt", expiresAt ?: JSONObject.NULL)

    /**
     * Código de TESTE como o gerador do dono o emite (plano `trial`, status `trialing`, preso ao aparelho):
     * assinado à mão para o teste escolher `issuedAt`/`expiresAt` e a identidade da licença.
     */
    fun trialToken(
        device: UUID,
        issuedAt: Instant,
        expiresAt: Instant,
        licenseId: UUID = UUID.randomUUID(),
        status: String = "trialing",
        plan: String = "trial",
    ): String = handSigned(
        JSONObject().put("version", 1).put("licenseId", licenseId.toString())
            .put("businessId", device.toString()).put("deviceId", device.toString())
            .put("plan", plan).put("status", status)
            .put("issuedAt", issuedAt.toString()).put("expiresAt", expiresAt.toString()),
    )

    /**
     * Código PAGO com prazo como o gerador do dono o emite (plano `monthly`, status `active`, preso ao aparelho):
     * assinado à mão para o teste escolher `issuedAt`/`expiresAt`, `licenseId` ou status forjado.
     */
    fun paidToken(
        device: UUID,
        issuedAt: Instant,
        expiresAt: Instant,
        licenseId: UUID = UUID.randomUUID(),
        status: String = "active",
        plan: String = "monthly",
    ): String = trialToken(
        device = device,
        issuedAt = issuedAt,
        expiresAt = expiresAt,
        licenseId = licenseId,
        status = status,
        plan = plan,
    )
}
