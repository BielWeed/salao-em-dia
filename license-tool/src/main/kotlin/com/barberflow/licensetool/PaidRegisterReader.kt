package com.barberflow.licensetool

import java.nio.file.Files
import java.nio.file.NoSuchFileException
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
 * Usa a mesma varredura tolerante de [TrialRegisterReader] (sem depender de cabeçalho, separador, BOM, data nem
 * codificação, e por isso lê igual arquivo de 5 ou de 7 colunas): em cada linha procura o próprio código de ativação
 * pelo prefixo, decodifica o payload e confere `deviceId`. Candidato ruim (truncado, outro aparelho, `trial`) é
 * ignorado e a leitura segue.
 *
 * DIFERENTE do teste grátis, aqui o que impede a conferência inteira (I/O, tamanho do arquivo, linha acima do teto)
 * vira [PaidHistory.Unreadable] e NÃO "sem histórico": gerar sem saber o vencimento anterior faria a renovação
 * deixar de somar sem ninguém perceber. Só o arquivo inexistente é "sem histórico".
 */
internal object PaidRegisterReader {
    private const val MAX_FILE_BYTES = 16L * 1024 * 1024
    private const val MAX_LINE_CHARS = 200_000
    private const val MAX_TOKEN_CHARS = 16_384
    private val TOKEN_REGEX = Regex("${TrialRegisterReader.TOKEN_PREFIX}[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")
    private val LINE_BREAKS = Regex("[\r\n]+")

    fun read(file: Path, deviceId: UUID): PaidHistory {
        val bytes = try {
            if (Files.size(file) > MAX_FILE_BYTES) return PaidHistory.Unreadable
            Files.readAllBytes(file)
        } catch (_: NoSuchFileException) {
            return PaidHistory.Loaded(latestPaidExpiresAt = null, hasLifetime = false)
        } catch (_: Exception) {
            return PaidHistory.Unreadable
        }

        // Latin-1 transforma qualquer byte em um caractere (nunca falha). Os NULs saem para o arquivo
        // "Unicode" do Excel (UTF-16) virar ASCII; o código é ASCII puro, o resto vira ruído inofensivo.
        val text = String(bytes.filter { it != 0.toByte() }.toByteArray(), Charsets.ISO_8859_1)

        var latestPaidExpiresAt: Instant? = null
        var hasLifetime = false
        val seen = HashSet<String>()
        for (line in text.split(LINE_BREAKS)) {
            // Linha enorme pode esconder um código: sem conferir tudo, não dá para afirmar o vencimento anterior.
            if (line.length > MAX_LINE_CHARS) return PaidHistory.Unreadable
            for (match in TOKEN_REGEX.findAll(line)) {
                val token = match.value
                if (token.length > MAX_TOKEN_CHARS || !seen.add(token)) continue
                when (val plan = planOf(token, deviceId)) {
                    is Plan.Lifetime -> hasLifetime = true
                    is Plan.Monthly -> {
                        val current = latestPaidExpiresAt
                        if (current == null || plan.expiresAt.isAfter(current)) latestPaidExpiresAt = plan.expiresAt
                    }
                    null -> Unit
                }
            }
        }
        return PaidHistory.Loaded(latestPaidExpiresAt = latestPaidExpiresAt, hasLifetime = hasLifetime)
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
