package com.barberflow.app.activation

import com.barberflow.app.licensing.LicenseVerifier
import com.barberflow.licensing.DeviceCode
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class ActivationProblem { NO_DEVICE_ID, STORAGE, INVALID_CODE, WRONG_DEVICE }

enum class ActivationResult { ACTIVATED, INVALID_CODE, WRONG_DEVICE, NO_DEVICE_ID, STORAGE }

/**
 * Retrato imutável do que a interface e o robô do WhatsApp precisam saber.
 * `automationAllowed` é a única porta do robô: só `activated`, nunca "ainda carregando".
 */
data class ActivationView(
    val initialized: Boolean,
    /** Código do aparelho já formatado para a dona do salão copiar; nulo se o aparelho não tem identificador. */
    val deviceCode: String?,
    val activated: Boolean,
    val problem: ActivationProblem?,
) {
    val automationAllowed: Boolean get() = activated
}

/**
 * Para o plano `lifetime` o relógio do celular não importa (o `LicenseVerifier` só o usa para recusar
 * `issuedAt` no futuro e para validar vencimento, que `lifetime` não tem). Um "agora" fixo e distante
 * impede que um relógio errado trave uma venda legítima; planos com vencimento ficam sempre vencidos
 * e são recusados.
 */
private val ACTIVATION_CLOCK: Instant = Instant.parse("9999-01-01T00:00:00Z")

private const val MAX_RAW_INPUT_CHARS = 65_536

/** Uma assinatura ES256 (64 bytes) em base64url sem padding tem sempre 86 caracteres. */
private const val SIGNATURE_CHARS = 86
/**
 * base64url de `{"alg":"ES256",`: todo código emitido pela ferramenta do dono começa assim (a ordem dos
 * campos é travada por teste em ActivationIssuerTest). Ancorar no prefixo inteiro, e não só em "eyJ",
 * evita que uma saudação colada antes do código ("Hey Joao" + quebra de linha vira "HeyJoaoeyJ...")
 * seja tomada pelo começo do token.
 */
private const val HEADER_START = "eyJhbGciOiJFUzI1NiIs"
private const val HEADER_MIN = 10
private const val PAYLOAD_MIN = 10
private const val SIGNATURE_MIN = 20

private fun isTokenChar(ch: Char): Boolean =
    ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-'

/**
 * Tira de um texto colado (WhatsApp, e-mail, bloco de notas) só o token de ativação: remove invisíveis
 * (`\p{Cf}`: espaço de largura zero, BOM...), espaços de qualquer tipo (inclusive NBSP), quebras de linha e
 * a marcação `*`, `~` e crase; depois extrai o token `a.b.c`. Nunca remove `_` nem `-`, que fazem parte do
 * token. Sem token reconhecível devolve texto vazio.
 *
 * A extração é linear no tamanho do texto: nada de expressão regular com retrocesso (um texto de 64 K sem
 * ponto chegou a levar 17 s). O texto é cortado em blocos de caracteres de token e pontos; em cada bloco, da
 * esquerda para a direita, vale o primeiro cabeçalho `eyJhbGciOiJFUzI1NiIs...` que fecha as três partes, de modo que uma frase terminada
 * em ponto antes do código ("Pronto, ta liberado. eyJ...") não vira parte do token.
 */
fun normalizeActivationInput(raw: String): String {
    if (raw.length > MAX_RAW_INPUT_CHARS) return ""
    val cleaned = StringBuilder(raw.length)
    for (ch in raw) {
        if (ch.isWhitespace() || Character.isSpaceChar(ch) || ch.isISOControl() ||
            ch.category == CharCategory.FORMAT || ch == '*' || ch == '~' || ch == '`'
        ) continue
        cleaned.append(ch)
    }
    var start = 0
    while (start < cleaned.length) {
        var end = start
        while (end < cleaned.length && (isTokenChar(cleaned[end]) || cleaned[end] == '.')) end++
        if (end > start) tokenIn(cleaned.substring(start, end))?.let { return it }
        start = end + 1
    }
    return ""
}

/** Primeiro token `eyJ...` . `payload` . `assinatura` dentro de um bloco só de caracteres de token e pontos. */
private fun tokenIn(block: String): String? {
    val parts = block.split('.')
    for (index in 0..parts.size - 3) {
        val header = parts[index]
        // A primeira ocorrência do prefixo é a única que precisa ser testada: se ela não deixa 10 caracteres,
        // as seguintes também não.
        val at = header.indexOf(HEADER_START)
        if (at < 0 || header.length - at < HEADER_MIN) continue
        val payload = parts[index + 1]
        val signature = parts[index + 2]
        if (payload.length < PAYLOAD_MIN || signature.length < SIGNATURE_MIN) continue
        // Texto colado logo depois ("...assinaturaObrigado"): a assinatura tem tamanho fixo.
        return "${header.substring(at)}.$payload.${signature.take(SIGNATURE_CHARS)}"
    }
    return null
}

/**
 * Fonte única de `automationAllowed`. Falha fechado: qualquer erro, em qualquer ponto, é "travado".
 *
 * `initialize`/`activate`/`deactivate` fazem E/S (fora da thread principal) e trocam um retrato
 * imutável; `view()` só lê esse retrato (sem E/S) e guarda o último resultado da verificação por
 * token + aparelho, então é barato o bastante para ser chamado a cada notificação.
 */
class ActivationController(
    private val store: ActivationStore,
    private val verifier: LicenseVerifier,
    private val deviceId: () -> UUID?,
) {
    private data class State(
        val initialized: Boolean = false,
        val token: String? = null,
        val storageProblem: Boolean = false,
    )

    private data class Cached(val state: State, val deviceId: UUID?, val view: ActivationView)

    private enum class Check { OK, WRONG_DEVICE, INVALID }

    private val mutex = Mutex()
    @Volatile private var state = State()
    @Volatile private var cached: Cached? = null

    /**
     * Lê o código guardado. Idempotente quando saudável; enquanto o problema for `STORAGE` tenta de
     * novo a cada chamada (o armazenamento pode ter voltado).
     */
    suspend fun initialize() {
        mutex.withLock {
            val current = state
            if (current.initialized && !current.storageProblem) return@withLock
            state = withContext(Dispatchers.IO) {
                try {
                    State(initialized = true, token = store.read())
                } catch (_: Exception) {
                    State(initialized = true, storageProblem = true)
                }
            }
        }
    }

    fun view(): ActivationView {
        val current = state
        val id = currentDeviceId()
        cached?.let { if (it.state == current && it.deviceId == id) return it.view }
        val computed = compute(current, id)
        cached = Cached(current, id, computed)
        return computed
    }

    /** Verifica antes de gravar; só grava o que verificou. Nunca lança. */
    suspend fun activate(input: String): ActivationResult = mutex.withLock {
        val id = currentDeviceId() ?: return@withLock ActivationResult.NO_DEVICE_ID
        val token = normalizeActivationInput(input)
        if (token.isEmpty()) return@withLock ActivationResult.INVALID_CODE
        when (check(token, id)) {
            Check.INVALID -> return@withLock ActivationResult.INVALID_CODE
            Check.WRONG_DEVICE -> return@withLock ActivationResult.WRONG_DEVICE
            Check.OK -> Unit
        }
        // Gravar e publicar o estado andam juntos e NÃO podem ser cancelados no meio: girar a tela ou sair
        // durante o fsync gravava o arquivo mas deixava o processo inteiro em "Ainda não ativado".
        val stored = withContext(NonCancellable) {
            val written = withContext(Dispatchers.IO) {
                try {
                    store.write(token)
                    true
                } catch (_: Exception) {
                    false
                }
            }
            if (written) state = State(initialized = true, token = token)
            written
        }
        if (!stored) return@withLock ActivationResult.STORAGE
        ActivationResult.ACTIVATED
    }

    /**
     * Esquece o código. Se o arquivo não puder ser apagado, `view()` mostra `STORAGE` (travado) só até a
     * próxima `initialize()`, que relê o arquivo e, com o código ainda lá, volta a liberar.
     */
    suspend fun deactivate() {
        mutex.withLock {
            withContext(NonCancellable) {
                val cleared = withContext(Dispatchers.IO) {
                    try {
                        store.clear()
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                state = State(initialized = true, token = null, storageProblem = !cleared)
            }
        }
    }

    private fun currentDeviceId(): UUID? = try {
        deviceId()
    } catch (_: Exception) {
        null
    }

    private fun compute(current: State, id: UUID?): ActivationView {
        val code = id?.let { runCatching { DeviceCode.format(it) }.getOrNull() }
        if (!current.initialized) return ActivationView(false, code, false, null)
        if (current.storageProblem) return ActivationView(true, code, false, ActivationProblem.STORAGE)
        if (id == null || code == null) return ActivationView(true, null, false, ActivationProblem.NO_DEVICE_ID)
        val token = current.token ?: return ActivationView(true, code, false, null)
        return when (check(token, id)) {
            Check.OK -> ActivationView(true, code, true, null)
            Check.WRONG_DEVICE -> ActivationView(true, code, false, ActivationProblem.WRONG_DEVICE)
            Check.INVALID -> ActivationView(true, code, false, ActivationProblem.INVALID_CODE)
        }
    }

    private fun check(token: String, id: UUID): Check = try {
        if (isLifetime(token, id)) {
            Check.OK
        } else {
            // Assinatura e chave certas, mas de outro aparelho? A conferência continua sendo do
            // LicenseVerifier: só lemos o deviceId declarado para perguntar a ele com esse id.
            val claimed = claimedDeviceId(token)
            if (claimed != null && claimed != id && isLifetime(token, claimed)) Check.WRONG_DEVICE else Check.INVALID
        }
    } catch (_: Exception) {
        Check.INVALID
    }

    private fun isLifetime(token: String, id: UUID): Boolean =
        verifier.verify(token, id, id, ACTIVATION_CLOCK)?.plan == "lifetime"

    private fun claimedDeviceId(token: String): UUID? = try {
        val payload = token.split('.')[1]
        val json = JSONObject(String(Base64.getUrlDecoder().decode(payload), Charsets.UTF_8))
        UUID.fromString(json.getString("deviceId"))
    } catch (_: Exception) {
        null
    }
}
