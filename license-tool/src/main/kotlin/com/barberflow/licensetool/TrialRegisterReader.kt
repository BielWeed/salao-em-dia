package com.barberflow.licensetool

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** O que o `registro.csv` diz sobre testes grátis anteriores de um aparelho. */
sealed class TrialHistory {
    /** Nenhum teste anterior (inclui registro ainda inexistente). */
    object None : TrialHistory()

    /** Não deu para conferir (arquivo ilegível, grande demais ou com linha acima do teto). */
    object Unknown : TrialHistory()

    /** [count] testes distintos do aparelho; [latestIssuedAt] é a emissão do mais recente. */
    data class Found(val latestIssuedAt: Instant, val count: Int) : TrialHistory()
}

/**
 * Lê o `registro.csv` só para descobrir se o aparelho já fez teste. Não depende de cabeçalho, separador, BOM,
 * data nem codificação: em cada linha procura o próprio código de ativação (prefixo fixo do cabeçalho ES256),
 * decodifica o payload e confere `plan == "trial"` e o mesmo `deviceId`. Qualquer candidato ruim é ignorado e a
 * leitura segue; o que impede a conferência inteira (I/O, tamanho) vira [TrialHistory.Unknown].
 */
internal object TrialRegisterReader {
    /** Base64url de `{"alg":"ES256",` (`eyJhbGci...`): o app e o gerador ancoram o código neste prefixo. */
    val TOKEN_PREFIX: String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString("{\"alg\":\"ES256\",".toByteArray(Charsets.US_ASCII))

    private const val MAX_FILE_BYTES = 16L * 1024 * 1024
    private const val MAX_LINE_CHARS = 200_000
    private const val MAX_TOKEN_CHARS = 16_384
    private const val READ_BUFFER_BYTES = 16 * 1024
    private val TOKEN_REGEX = Regex("$TOKEN_PREFIX[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")

    fun read(file: Path, deviceId: UUID): TrialHistory {
        var skippedLongLine = false
        val seen = LinkedHashMap<String, Instant>()

        fun processLine(line: String) {
            for (match in TOKEN_REGEX.findAll(line)) {
                val token = match.value
                if (token.length > MAX_TOKEN_CHARS || token in seen) continue
                trialIssuedAt(token, deviceId)?.let { seen[token] = it }
            }
        }

        val input = try {
            if (Files.size(file) > MAX_FILE_BYTES) return TrialHistory.Unknown
            Files.newInputStream(file)
        } catch (_: NoSuchFileException) {
            return TrialHistory.None
        } catch (_: Exception) {
            return TrialHistory.Unknown
        }

        try {
            input.use { stream ->
                val buffer = ByteArray(READ_BUFFER_BYTES)
                val line = StringBuilder()
                var totalBytes = 0L
                var inLongLine = false
                while (true) {
                    val read = stream.read(buffer)
                    if (read == -1) break
                    totalBytes += read
                    if (totalBytes > MAX_FILE_BYTES) return TrialHistory.Unknown
                    for (i in 0 until read) {
                        val b = buffer[i]
                        // Os NULs saem sem boxing para o arquivo "Unicode" do Excel (UTF-16) virar ASCII.
                        if (b == 0.toByte()) continue
                        val ch = (b.toInt() and 0xFF).toChar()
                        if (ch == '\r' || ch == '\n') {
                            if (!inLongLine && line.isNotEmpty()) {
                                processLine(line.toString())
                                line.setLength(0)
                            }
                            inLongLine = false
                        } else if (!inLongLine) {
                            if (line.length >= MAX_LINE_CHARS) {
                                skippedLongLine = true
                                inLongLine = true
                                line.setLength(0)
                            } else {
                                line.append(ch)
                            }
                        }
                    }
                }
                if (!inLongLine && line.isNotEmpty()) {
                    processLine(line.toString())
                }
            }
        } catch (_: Exception) {
            return TrialHistory.Unknown
        }

        if (seen.isNotEmpty()) return TrialHistory.Found(seen.values.max(), seen.size)
        return if (skippedLongLine) TrialHistory.Unknown else TrialHistory.None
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
