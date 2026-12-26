package com.barberflow.licensetool

import java.nio.file.Path
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** O que o `registro.csv` diz sobre códigos pagos (`monthly`) e permanentes (`lifetime`) de um aparelho. */
sealed class PaidHistory {
    /**
     * Registro lido por inteiro (ou ainda inexistente). [latestPaidExpiresAt] é o MAIOR `expiresAt` entre os códigos
     * pagos do aparelho (vencidos ou não: quem decide se ainda vale é quem calcula o novo vencimento);
     * [hasLifetime] diz se há código permanente do aparelho.
     */
    data class Loaded(val latestPaidExpiresAt: Instant?, val hasLifetime: Boolean) : PaidHistory()

    /** O registro existe mas não deu para ler tudo (trancado pelo Excel, ilegível, grande demais, linha acima do teto). */
    object Unreadable : PaidHistory()
}

/**
 * Lê o `registro.csv` para achar o plano pago mais longo e o código permanente de um aparelho.
 *
 * Usa [RegisterCsvReader] para respeitar aspas e colunas e extrair o código somente da coluna de token
 * (`codigo_ativacao`/`token`), nunca da coluna `cliente`.
 *
 * DIFERENTE do teste grátis, aqui o que impede a conferência inteira (I/O, tamanho do arquivo, linha acima do teto,
 * token acima do teto, cabeçalho ambíguo ou aspas não fechadas) vira [PaidHistory.Unreadable] e NÃO "sem histórico":
 * gerar sem saber o vencimento anterior faria a renovação deixar de somar sem ninguém perceber. Só o arquivo inexistente
 * é "sem histórico".
 */
internal object PaidRegisterReader {
    fun read(file: Path, deviceId: UUID): PaidHistory {
        var latestPaidExpiresAt: Instant? = null
        var hasLifetime = false
        val seen = HashSet<String>()

        val outcome = RegisterCsvReader.scanTokens(
            file = file,
            failOnLongLine = true,
            failOnOversizedToken = true,
        ) { token ->
            if (!seen.add(token)) return@scanTokens
            when (val plan = planOf(token, deviceId)) {
                is Plan.Lifetime -> hasLifetime = true
                is Plan.Monthly -> {
                    val current = latestPaidExpiresAt
                    if (current == null || plan.expiresAt.isAfter(current)) latestPaidExpiresAt = plan.expiresAt
                }
                null -> Unit
            }
        }

        return when (outcome) {
            RegisterCsvReader.ScanOutcome.Missing -> PaidHistory.Loaded(latestPaidExpiresAt = null, hasLifetime = false)
            RegisterCsvReader.ScanOutcome.Unreadable -> PaidHistory.Unreadable
            is RegisterCsvReader.ScanOutcome.Completed -> PaidHistory.Loaded(
                latestPaidExpiresAt = latestPaidExpiresAt,
                hasLifetime = hasLifetime,
            )
        }
    }

    private sealed class Plan {
        object Lifetime : Plan()
        data class Monthly(val expiresAt: Instant) : Plan()
    }

    /** O plano (`lifetime` ou `monthly` com vencimento) do código se ele é DESTE aparelho; senão null (qualquer erro = não é). */
    private fun planOf(token: String, deviceId: UUID): Plan? = try {
        val payload = Base64.getUrlDecoder().decode(token.split('.')[1])
        val claims = SimpleJson.parseObject(String(payload, Charsets.UTF_8))
        val device = UUID.fromString(claims["deviceId"] as? String ?: "")
        if (device != deviceId) {
            null
        } else {
            when (claims["plan"]) {
                "lifetime" -> Plan.Lifetime
                "monthly" -> Plan.Monthly(Instant.parse(claims["expiresAt"] as String))
                else -> null
            }
        }
    } catch (_: Exception) {
        null
    }
}
