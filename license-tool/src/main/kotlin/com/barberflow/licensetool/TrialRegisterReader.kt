package com.barberflow.licensetool

import java.nio.file.Path
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** O que o `registro.csv` diz sobre testes grátis anteriores de um aparelho. */
sealed class TrialHistory {
    /** Nenhum teste anterior (inclui registro ainda inexistente). */
    object None : TrialHistory()

    /** Não deu para conferir (arquivo ilegível, grande demais, cabeçalho ambíguo ou linha acima do teto). */
    object Unknown : TrialHistory()

    /** [count] testes distintos do aparelho; [latestIssuedAt] é a emissão do mais recente. */
    data class Found(val latestIssuedAt: Instant, val count: Int) : TrialHistory()
}

/**
 * Lê o `registro.csv` só para descobrir se o aparelho já fez teste. Usa [RegisterCsvReader] para respeitar
 * aspas e colunas e extrair o código somente da coluna de token (`codigo_ativacao`/`token`), nunca da coluna
 * `cliente`. Qualquer candidato ruim é ignorado e a leitura segue; o que impede a conferência inteira (I/O,
 * tamanho, cabeçalho ambíguo ou aspas não fechadas) vira [TrialHistory.Unknown].
 */
internal object TrialRegisterReader {
    /** Base64url de `{"alg":"ES256",` (`eyJhbGci...`): o app e o gerador ancoram o código neste prefixo. */
    val TOKEN_PREFIX: String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString("{\"alg\":\"ES256\",".toByteArray(Charsets.US_ASCII))

    fun read(file: Path, deviceId: UUID): TrialHistory {
        val seen = LinkedHashMap<String, Instant>()
        val outcome = RegisterCsvReader.scanTokens(
            file = file,
            failOnLongLine = false,
            failOnOversizedToken = false,
        ) { token ->
            if (token in seen) return@scanTokens
            trialIssuedAt(token, deviceId)?.let { seen[token] = it }
        }

        return when (outcome) {
            RegisterCsvReader.ScanOutcome.Missing -> TrialHistory.None
            RegisterCsvReader.ScanOutcome.Unreadable -> TrialHistory.Unknown
            is RegisterCsvReader.ScanOutcome.Completed -> when {
                seen.isNotEmpty() -> TrialHistory.Found(seen.values.max(), seen.size)
                outcome.skippedLongLine -> TrialHistory.Unknown
                else -> TrialHistory.None
            }
        }
    }

    /** `issuedAt` do código se ele é um teste DESTE aparelho; senão null (qualquer erro = não é). */
    private fun trialIssuedAt(token: String, deviceId: UUID): Instant? = try {
        val payload = Base64.getUrlDecoder().decode(token.split('.')[1])
        val claims = SimpleJson.parseObject(String(payload, Charsets.UTF_8))
        val device = UUID.fromString(claims["deviceId"] as? String ?: "")
        if (claims["plan"] == "trial" && device == deviceId) Instant.parse(claims["issuedAt"] as String) else null
    } catch (_: Exception) {
        null
    }
}
