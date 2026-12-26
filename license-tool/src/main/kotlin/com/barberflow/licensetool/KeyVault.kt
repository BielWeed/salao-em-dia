package com.barberflow.licensetool

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID

/**
 * Cofre local da chave de venda e do registro de códigos de ativação emitidos.
 *
 * A chave privada fica somente no arquivo `chave-venda.pk8` dentro da pasta informada e nunca é
 * exibida nem registrada em mensagens de erro.
 */
class KeyVault(private val dir: File) {
    private val privateKeyFile = File(dir, PRIVATE_KEY_FILE)
    private val kidFile = File(dir, KID_FILE)
    private val registerFile = File(dir, REGISTER_FILE)

    /**
     * Gera um novo par EC P-256, grava a chave privada em PKCS#8 (`chave-venda.pk8`) e o
     * identificador em `chave-venda.kid`, e devolve a chave pública em SPKI Base64.
     *
     * Lança [IllegalStateException] se `chave-venda.pk8` já existir (nunca sobrescreve).
     */
    fun create(kid: String): String {
        require(isValidKid(kid)) { "Identificador da chave (kid) inválido." }

        if (privateKeyFile.exists()) {
            throw IllegalStateException(
                "Já existe uma chave de venda nesta pasta (${dir.absolutePath}). Por segurança, nada foi substituído.",
            )
        }

        Files.createDirectories(dir.toPath())

        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

        // O kid vai primeiro: se algo falhar no meio, nunca sobra uma chave privada sem nome
        // (que `create` se recusaria a substituir e `load` não conseguiria usar).
        Files.writeString(kidFile.toPath(), kid, Charsets.UTF_8)
        val privateBytes = pair.private.encoded
        try {
            Files.write(
                privateKeyFile.toPath(),
                privateBytes,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )
        } catch (_: FileAlreadyExistsException) {
            throw IllegalStateException(
                "Já existe uma chave de venda nesta pasta (${dir.absolutePath}). Por segurança, nada foi substituído.",
            )
        } finally {
            privateBytes.fill(0.toByte())
        }

        return Base64.getEncoder().encodeToString(pair.public.encoded)
    }

    /** Carrega o identificador (`chave-venda.kid`) e a chave privada (`chave-venda.pk8`). */
    fun load(): Pair<String, ECPrivateKey> {
        if (!privateKeyFile.exists() || !kidFile.exists()) {
            throw IllegalStateException(
                "A chave de venda não foi encontrada em ${dir.absolutePath}. " +
                    "Se este computador é novo, copie para essa pasta a cópia de segurança (pen drive) " +
                    "da pasta SalaoEmDia-Licencas. Sem a chave não é possível gerar códigos de ativação.",
            )
        }

        val kid = Files.readString(kidFile.toPath(), Charsets.UTF_8).trimStart('\uFEFF').trim()
        if (!isValidKid(kid)) {
            throw IllegalStateException("O arquivo $KID_FILE está vazio ou inválido.")
        }

        val privateBytes = Files.readAllBytes(privateKeyFile.toPath())
        val privateKey = try {
            val generated = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privateBytes))
            generated as? ECPrivateKey
                ?: throw IllegalStateException("O arquivo $PRIVATE_KEY_FILE não contém uma chave EC válida.")
        } catch (e: IllegalStateException) {
            throw e
        } catch (_: Exception) {
            throw IllegalStateException("Não foi possível ler a chave de venda em ${dir.absolutePath}.")
        } finally {
            privateBytes.fill(0.toByte())
        }

        requireP256(privateKey.params)
        return kid to privateKey
    }

    /**
     * Acrescenta uma linha no registro local (`registro.csv`) com o código de ativação emitido.
     * O arquivo é UTF-8 com BOM (escrito só na criação) para o Excel do Windows ler os acentos
     * do nome do cliente; `cliente` é opcional. As colunas `tipo`
     * (`permanente`|`teste`|`mensal`|`trimestral`|`semestral`) e `vence` (ISO do `expiresAt`, vazio no
     * permanente) ficam NO FIM da linha. Arquivo antigo de 5 colunas
     * continua recebendo linhas e o cabeçalho dele NÃO é reescrito (só arquivo novo ganha o de 7).
     */
    fun record(
        deviceCode: String,
        licenseId: String,
        token: String,
        cliente: String = "",
        tipo: String = TYPE_PERMANENT,
        vence: String = "",
        emitidoEm: Instant = Instant.now(),
    ) {
        require(tipo in VALID_TYPES) { "Tipo de registro inválido." }
        Files.createDirectories(dir.toPath())
        val needsHeader = !registerFile.exists() || registerFile.length() == 0L
        val timestamp = emitidoEm.truncatedTo(ChronoUnit.SECONDS).toString()

        val payload = buildString {
            if (needsHeader) {
                append(UTF8_BOM)
                append(CSV_HEADER)
                append('\n')
            }
            append(csvCell(timestamp))
            append(',')
            append(csvCell(cliente.trim()))
            append(',')
            append(csvCell(deviceCode))
            append(',')
            append(csvCell(licenseId))
            append(',')
            append(csvCell(token))
            append(',')
            append(csvCell(tipo))
            append(',')
            append(csvCell(vence))
            append('\n')
        }

        Files.writeString(
            registerFile.toPath(),
            payload,
            Charsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
        )
    }

    /**
     * Confere no `registro.csv` se o aparelho já fez teste grátis. Chamar ANTES de [record], para o teste
     * que está sendo emitido não aparecer como "anterior". Nunca lança: o que não der para ler vira
     * [TrialHistory.Unknown].
     */
    fun previousTrials(deviceId: UUID): TrialHistory = TrialRegisterReader.read(registerFile.toPath(), deviceId)

    /**
     * Lê no `registro.csv` o plano PAGO mais longo (`monthly`) e se há código permanente (`lifetime`) do aparelho.
     * Chamar ANTES de [record]. Diferente de [previousTrials], o que não puder ser lido NÃO vira "sem histórico":
     * vira [PaidHistory.Unreadable] e quem chama não deve gerar o código.
     */
    fun paidHistory(deviceId: UUID): PaidHistory = PaidRegisterReader.read(registerFile.toPath(), deviceId)

    private fun isValidKid(kid: String): Boolean =
        kid.isNotBlank() &&
            kid.length <= 128 &&
            kid.none { it.isWhitespace() || it.code < 0x20 || it == '"' || it == '\\' }

    /**
     * Uma célula por linha: quebras viram espaço; início de fórmula (`=`, `+`, `-`, `@`, `\t`, `\r`)
     * ganha apóstrofo para evitar CSV Formula Injection; vírgula e aspas pedem aspas e dobram as aspas.
     */
    private fun csvCell(value: String): String {
        val rawClean = value.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ')
        val startsWithFormula =
            (value.isNotEmpty() && value[0] in FORMULA_TRIGGERS) ||
                (rawClean.isNotEmpty() && rawClean[0] in FORMULA_TRIGGERS)
        val clean = if (startsWithFormula) "'$rawClean" else rawClean
        return if (clean.contains(',') || clean.contains('"')) {
            "\"${clean.replace("\"", "\"\"")}\""
        } else {
            clean
        }
    }

    companion object {
        const val PRIVATE_KEY_FILE = "chave-venda.pk8"
        const val KID_FILE = "chave-venda.kid"
        const val REGISTER_FILE = "registro.csv"
        const val CSV_HEADER = "data,cliente,codigo_aparelho,license_id,codigo_ativacao,tipo,vence"
        const val TYPE_PERMANENT = "permanente"
        const val TYPE_TRIAL = "teste"
        const val TYPE_MONTHLY = "mensal"
        const val TYPE_QUARTERLY = "trimestral"
        const val TYPE_SEMIANNUAL = "semestral"
        private val VALID_TYPES = setOf(TYPE_PERMANENT, TYPE_TRIAL, TYPE_MONTHLY, TYPE_QUARTERLY, TYPE_SEMIANNUAL)
        private val FORMULA_TRIGGERS = charArrayOf('=', '+', '-', '@', '\t', '\r')
        private const val UTF8_BOM = "\uFEFF"
    }
}
