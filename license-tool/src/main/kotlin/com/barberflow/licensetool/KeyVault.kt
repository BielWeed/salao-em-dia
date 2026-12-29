package com.barberflow.licensetool

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Erro ao criar ou substituir `registro.csv.bak` antes de gravar no registro principal.
 * Herda de [IOException] (não de [java.nio.file.FileSystemException]) para distinguir falhas na
 * cópia de segurança de travas no próprio `registro.csv`, sem expor caminhos crus do sistema.
 */
internal class RegisterBackupException(cause: Throwable) : IOException(
    "Não foi possível criar ou atualizar a cópia de segurança ${KeyVault.REGISTER_BACKUP_FILE}.",
    cause,
)

/**
 * Cofre local da chave de venda e do registro de códigos de ativação emitidos.
 *
 * A chave privada fica somente no arquivo `chave-venda.pk8` dentro da pasta informada e nunca é
 * exibida nem registrada em mensagens de erro.
 */
class KeyVault internal constructor(
    private val dir: File,
    private val kidWriter: (Path, String) -> Unit,
) {
    constructor(dir: File) : this(
        dir = dir,
        kidWriter = { path, content ->
            Files.writeString(
                path,
                content,
                Charsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )
        },
    )

    private val privateKeyFile = File(dir, PRIVATE_KEY_FILE)
    private val kidFile = File(dir, KID_FILE)
    private val registerFile = File(dir, REGISTER_FILE)

    /**
     * Gera um novo par EC P-256, grava a chave privada em PKCS#8 (`chave-venda.pk8`) e o
     * identificador em `chave-venda.kid`, e devolve a chave pública em SPKI Base64.
     *
     * Lança [IllegalStateException] se `chave-venda.pk8` ou `chave-venda.kid` já existir
     * (nunca sobrescreve). Se a escrita de `chave-venda.kid` falhar após gravar `chave-venda.pk8`,
     * apaga a `.pk8` recém-criada para não deixar o par pela metade.
     */
    fun create(kid: String): String {
        require(isValidKid(kid)) { "Identificador da chave (kid) inválido." }

        if (Files.exists(privateKeyFile.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            Files.exists(kidFile.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IllegalStateException(
                "Já existe uma chave de venda nesta pasta (${dir.absolutePath}). Por segurança, nada foi substituído.",
            )
        }

        VaultFileSecurity.createRestrictedDirectory(dir.toPath())

        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

        val privateBytes = pair.private.encoded
        try {
            VaultFileSecurity.writeRestrictedNewFile(privateKeyFile.toPath(), privateBytes)
        } catch (_: FileAlreadyExistsException) {
            throw IllegalStateException(
                "Já existe uma chave de venda nesta pasta (${dir.absolutePath}). Por segurança, nada foi substituído.",
            )
        } finally {
            privateBytes.fill(0.toByte())
        }

        try {
            kidWriter(kidFile.toPath(), kid)
        } catch (_: FileAlreadyExistsException) {
            val exists = IllegalStateException(
                "Já existe uma chave de venda nesta pasta (${dir.absolutePath}). Por segurança, nada foi substituído.",
            )
            try {
                Files.deleteIfExists(privateKeyFile.toPath())
            } catch (cleanupError: Throwable) {
                exists.addSuppressed(cleanupError)
            }
            throw exists
        } catch (e: Throwable) {
            try {
                Files.deleteIfExists(privateKeyFile.toPath())
            } catch (cleanupError: Throwable) {
                e.addSuppressed(cleanupError)
            }
            throw e
        }

        return Base64.getEncoder().encodeToString(pair.public.encoded)
    }

    /** Carrega o identificador (`chave-venda.kid`) e a chave privada (`chave-venda.pk8`). */
    fun load(): Pair<String, ECPrivateKey> {
        val privateKeyPath = privateKeyFile.toPath()
        val kidPath = kidFile.toPath()
        if (Files.isSymbolicLink(privateKeyPath)) {
            throw IllegalStateException("O arquivo $PRIVATE_KEY_FILE não pode ser um link simbólico.")
        }
        if (Files.isSymbolicLink(kidPath)) {
            throw IllegalStateException("O arquivo $KID_FILE não pode ser um link simbólico.")
        }
        if (!Files.exists(privateKeyPath, LinkOption.NOFOLLOW_LINKS) ||
            !Files.exists(kidPath, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IllegalStateException(missingKeyMessage())
        }

        val kidBytes = when (val result = VaultFileSecurity.readRegularFileBytesNoFollow(kidPath, MAX_KID_FILE_BYTES)) {
            is RegularFileReadResult.Ok -> result.bytes
            RegularFileReadResult.Missing -> throw IllegalStateException(missingKeyMessage())
            RegularFileReadResult.SymbolicLink -> throw IllegalStateException(
                "O arquivo $KID_FILE não pode ser um link simbólico.",
            )
            RegularFileReadResult.NotRegular,
            RegularFileReadResult.TooLarge,
            RegularFileReadResult.Unreadable,
            -> throw IllegalStateException("O arquivo $KID_FILE está vazio ou inválido.")
        }
        val kid = try {
            decodeStrictUtf8(kidBytes, KID_FILE, subject = "Arquivo")
                .trimStart('\uFEFF')
                .trim()
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("O arquivo $KID_FILE está vazio ou inválido (UTF-8 inválido).", e)
        } catch (_: Exception) {
            throw IllegalStateException("O arquivo $KID_FILE está vazio ou inválido.")
        }
        if (!isValidKid(kid)) {
            throw IllegalStateException("O arquivo $KID_FILE está vazio ou inválido.")
        }

        val privateBytes = when (val result = VaultFileSecurity.readRegularFileBytesNoFollow(privateKeyPath, MAX_PRIVATE_KEY_FILE_BYTES)) {
            is RegularFileReadResult.Ok -> result.bytes
            RegularFileReadResult.Missing -> throw IllegalStateException(missingKeyMessage())
            RegularFileReadResult.SymbolicLink -> throw IllegalStateException(
                "O arquivo $PRIVATE_KEY_FILE não pode ser um link simbólico.",
            )
            RegularFileReadResult.NotRegular,
            RegularFileReadResult.TooLarge,
            RegularFileReadResult.Unreadable,
            -> throw IllegalStateException("Não foi possível ler a chave de venda em ${dir.absolutePath}.")
        }
        val privateKey = try {
            if (privateBytes.isEmpty()) {
                throw IllegalStateException("Não foi possível ler a chave de venda em ${dir.absolutePath}.")
            }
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

    private fun missingKeyMessage(): String =
        "A chave de venda não foi encontrada em ${dir.absolutePath}. " +
            "Se este computador é novo, copie para essa pasta a cópia de segurança (pen drive) " +
            "da pasta SalaoEmDia-Licencas. Sem a chave não é possível gerar códigos de ativação."

    /**
     * Acrescenta uma linha no registro local (`registro.csv`) com o código de ativação emitido.
     * O arquivo é UTF-8 com BOM (escrito só na criação) para o Excel do Windows ler os acentos
     * do nome do cliente; `cliente` é opcional. Quando o arquivo já existe com conteúdo (além de
     * apenas BOM), preserva o encoding (`UTF-8`, `UTF-16LE`, `UTF-16BE`) e o delimitador real
     * (`,`, `;` ou `\t`, respeitando diretiva `sep=`), grava antes uma cópia segura em
     * `registro.csv.bak` (permissões restritas via [VaultFileSecurity] + `force(true)` + rename
     * atômico), sincroniza a gravação com `force(true)` e reverte com `truncate(size)` se a escrita
     * falhar no meio. As colunas `tipo` (`permanente`|`teste`|`mensal`|`trimestral`|`semestral`) e
     * `vence` (ISO do `expiresAt`, vazio no permanente) ficam NO FIM da linha. Arquivo antigo de
     * 5 colunas continua recebendo linhas e o cabeçalho dele NÃO é reescrito (só arquivo novo ou
     * vazio/so-BOM ganha o de 7 com `,`).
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
        recordWithWriter(
            deviceCode = deviceCode,
            licenseId = licenseId,
            token = token,
            cliente = cliente,
            tipo = tipo,
            vence = vence,
            emitidoEm = emitidoEm,
            writeBuffer = ::writeAll,
        )
    }

    internal fun recordWithWriter(
        deviceCode: String,
        licenseId: String,
        token: String,
        cliente: String = "",
        tipo: String = TYPE_PERMANENT,
        vence: String = "",
        emitidoEm: Instant = Instant.now(),
        writeBuffer: (FileChannel, ByteBuffer) -> Unit,
    ) {
        require(tipo in VALID_TYPES) { "Tipo de registro inválido." }
        VaultFileSecurity.createRestrictedDirectory(dir.toPath())
        val timestamp = emitidoEm.truncatedTo(ChronoUnit.SECONDS).toString()
        val registerPath = registerFile.toPath().toAbsolutePath().normalize()
        val mutex = REGISTER_LOCKS.computeIfAbsent(registerPath) { Any() }

        synchronized(mutex) {
            if (Files.isSymbolicLink(registerPath)) {
                throw IllegalStateException(
                    "O arquivo $REGISTER_FILE não pode ser um link simbólico. Nada foi gravado.",
                )
            }
            if (!Files.exists(registerPath, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    VaultFileSecurity.writeRestrictedNewFile(registerPath, ByteArray(0))
                } catch (_: FileAlreadyExistsException) {
                    // Outro processo criou registro.csv entre a checagem e a abertura: segue para abri-lo.
                }
            }
            val openedChannel = try {
                FileChannel.open(
                    registerPath,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS,
                )
            } catch (e: IOException) {
                if (Files.isSymbolicLink(registerPath)) {
                    throw IllegalStateException(
                        "O arquivo $REGISTER_FILE não pode ser um link simbólico. Nada foi gravado.",
                        e,
                    )
                }
                throw e
            }
            openedChannel.use { channel ->
                val attrs = try {
                    Files.readAttributes(registerPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (e: IOException) {
                    if (Files.isSymbolicLink(registerPath)) {
                        throw IllegalStateException(
                            "O arquivo $REGISTER_FILE não pode ser um link simbólico. Nada foi gravado.",
                            e,
                        )
                    }
                    throw e
                }
                if (attrs.isSymbolicLink || Files.isSymbolicLink(registerPath)) {
                    throw IllegalStateException(
                        "O arquivo $REGISTER_FILE não pode ser um link simbólico. Nada foi gravado.",
                    )
                }
                if (!attrs.isRegularFile || attrs.isOther) {
                    throw AccessDeniedException(registerPath.toString())
                }
                channel.lock().use {
                    val size = channel.size()
                    val encoding: RegisterEncoding
                    val needsHeader: Boolean
                    val needsLeadingNewline: Boolean
                    when {
                        size == 0L -> {
                            encoding = RegisterEncoding.UTF8
                            needsHeader = true
                            needsLeadingNewline = false
                        }
                        size == 1L -> {
                            encoding = RegisterEncoding.UTF8
                            needsHeader = false
                            val lastByte = ByteBuffer.allocate(1)
                            readFullyAt(channel, lastByte, 0L)
                            val b = lastByte.get(0)
                            needsLeadingNewline = b != LF_BYTE && b != CR_BYTE
                        }
                        else -> {
                            val headerLen = minOf(size, 4L).toInt()
                            val header = ByteBuffer.allocate(headerLen)
                            readFullyAt(channel, header, 0L)
                            val b0 = header.get(0)
                            val b1 = header.get(1)
                            val isUtf32Le = headerLen == 4 &&
                                b0 == 0xFF.toByte() &&
                                b1 == 0xFE.toByte() &&
                                header.get(2) == 0x00.toByte() &&
                                header.get(3) == 0x00.toByte()
                            val isUtf32Be = headerLen == 4 &&
                                b0 == 0x00.toByte() &&
                                b1 == 0x00.toByte() &&
                                header.get(2) == 0xFE.toByte() &&
                                header.get(3) == 0xFF.toByte()
                            if (isUtf32Le || isUtf32Be) {
                                throw IllegalStateException(
                                    "O arquivo $REGISTER_FILE usa UTF-32, formato não suportado. Nada foi gravado.",
                                )
                            }
                            encoding = when {
                                b0 == 0xFF.toByte() && b1 == 0xFE.toByte() -> RegisterEncoding.UTF16_LE
                                b0 == 0xFE.toByte() && b1 == 0xFF.toByte() -> RegisterEncoding.UTF16_BE
                                else -> RegisterEncoding.UTF8
                            }
                            if (encoding == RegisterEncoding.UTF8) {
                                val isUtf8BomOnly = size == 3L &&
                                    b0 == 0xEF.toByte() &&
                                    b1 == 0xBB.toByte() &&
                                    header.get(2) == 0xBF.toByte()
                                if (isUtf8BomOnly) {
                                    // Arquivo contém apenas o BOM UTF-8: escreve cabeçalho + linha sem repetir o BOM.
                                    needsHeader = true
                                    needsLeadingNewline = false
                                } else {
                                    needsHeader = false
                                    val lastByte = ByteBuffer.allocate(1)
                                    readFullyAt(channel, lastByte, size - 1L)
                                    val last = lastByte.get(0)
                                    needsLeadingNewline = last != LF_BYTE && last != CR_BYTE
                                }
                            } else {
                                if (size % 2L != 0L) {
                                    throw IllegalStateException(
                                        "O arquivo $REGISTER_FILE em ${encoding.charset.name()} está desalinhado (tamanho ímpar em bytes). Nada foi gravado.",
                                    )
                                }
                                if (size == 2L) {
                                    // Arquivo contém apenas o BOM UTF-16: escreve cabeçalho + linha sem repetir o BOM.
                                    needsHeader = true
                                    needsLeadingNewline = false
                                } else {
                                    needsHeader = false
                                    val lastTwo = ByteBuffer.allocate(2)
                                    readFullyAt(channel, lastTwo, size - 2L)
                                    val u0 = lastTwo.get(0).toInt() and 0xFF
                                    val u1 = lastTwo.get(1).toInt() and 0xFF
                                    val lastUnit = if (encoding == RegisterEncoding.UTF16_LE) {
                                        u0 or (u1 shl 8)
                                    } else {
                                        (u0 shl 8) or u1
                                    }
                                    if (lastUnit.toChar().isHighSurrogate()) {
                                        throw IllegalStateException(
                                            "O arquivo $REGISTER_FILE em ${encoding.charset.name()} termina com caractere incompleto. Nada foi gravado.",
                                        )
                                    }
                                    needsLeadingNewline = lastUnit != '\n'.code && lastUnit != '\r'.code
                                }
                            }
                        }
                    }

                    val delimiter = if (needsHeader) {
                        ','
                    } else {
                        when (
                            val detected = RegisterCsvReader.detectDelimiter(
                                channel = channel,
                                size = size,
                                isUtf16 = encoding != RegisterEncoding.UTF8,
                                charset = encoding.charset,
                            )
                        ) {
                            is RegisterCsvReader.DelimiterDetection.Found -> detected.delimiter
                            RegisterCsvReader.DelimiterDetection.None -> ','
                            RegisterCsvReader.DelimiterDetection.Conflict -> throw IllegalStateException(
                                "O arquivo $REGISTER_FILE possui diretivas sep= conflitantes. Nada foi gravado.",
                            )
                            RegisterCsvReader.DelimiterDetection.InvalidEncoding -> throw IllegalStateException(
                                "O arquivo $REGISTER_FILE em ${encoding.charset.name()} contém caracteres inválidos. Nada foi gravado.",
                            )
                            RegisterCsvReader.DelimiterDetection.LineTooLong -> throw IllegalStateException(
                                "O arquivo $REGISTER_FILE possui uma linha inicial acima do limite suportado. Nada foi gravado.",
                            )
                        }
                    }

                    if (size > 0L && !needsHeader) {
                        // Sob Windows, FileChannel.lock() sobre registro.csv bloqueia rename sobre o
                        // próprio arquivo travado; por isso mantemos o lock no registro.csv, gravamos
                        // backup atômico restrito em registro.csv.bak antes de escrever e aplicamos
                        // force(true) + truncate(size) em caso de falha parcial no append.
                        val backupPath = registerPath.resolveSibling(REGISTER_BACKUP_FILE)
                        val tempBackup = registerPath.resolveSibling("$REGISTER_BACKUP_FILE.${UUID.randomUUID()}.tmp")
                        var primaryError: Throwable? = null
                        try {
                            VaultFileSecurity.writeRestrictedNewFile(tempBackup, channel, size)
                            moveManifestAtomically(tempBackup, backupPath)
                        } catch (e: IOException) {
                            val backupError = RegisterBackupException(e)
                            primaryError = backupError
                            throw backupError
                        } catch (e: Throwable) {
                            primaryError = e
                            throw e
                        } finally {
                            try {
                                Files.deleteIfExists(tempBackup)
                            } catch (cleanupError: Throwable) {
                                primaryError?.addSuppressed(cleanupError)
                            }
                        }
                    }

                    val payload = buildString {
                        if (needsHeader) {
                            if (encoding == RegisterEncoding.UTF8 && size == 0L) {
                                append(UTF8_BOM)
                            }
                            append(CSV_HEADER)
                            append('\n')
                        } else if (needsLeadingNewline) {
                            append('\n')
                        }
                        append(csvCell(timestamp, delimiter))
                        append(delimiter)
                        append(csvCell(cliente.trim(), delimiter))
                        append(delimiter)
                        append(csvCell(deviceCode, delimiter))
                        append(delimiter)
                        append(csvCell(licenseId, delimiter))
                        append(delimiter)
                        append(csvCell(token, delimiter))
                        append(delimiter)
                        append(csvCell(tipo, delimiter))
                        append(delimiter)
                        append(csvCell(vence, delimiter))
                        append('\n')
                    }

                    // UTF_8, UTF_16LE e UTF_16BE nunca emitem BOM em toByteArray().
                    val buffer = ByteBuffer.wrap(payload.toByteArray(encoding.charset))
                    var writeStarted = false
                    try {
                        channel.position(size)
                        writeStarted = true
                        writeBuffer(channel, buffer)
                        channel.force(true)
                    } catch (e: Throwable) {
                        if (writeStarted) {
                            try {
                                channel.truncate(size)
                                channel.force(true)
                            } catch (rollbackError: Throwable) {
                                e.addSuppressed(rollbackError)
                            }
                        }
                        throw e
                    }
                }
            }
        }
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

    private fun writeAll(channel: FileChannel, buffer: ByteBuffer) {
        while (buffer.hasRemaining()) {
            channel.write(buffer)
        }
    }

    private fun readFullyAt(channel: FileChannel, buffer: ByteBuffer, position: Long) {
        var pos = position
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, pos)
            if (read == -1) {
                throw IOException("Leitura incompleta de $REGISTER_FILE na posição $pos.")
            }
            pos += read
        }
    }

    private enum class RegisterEncoding(val charset: Charset) {
        UTF8(Charsets.UTF_8),
        UTF16_LE(Charsets.UTF_16LE),
        UTF16_BE(Charsets.UTF_16BE),
    }

    private fun isValidKid(kid: String): Boolean =
        kid.isNotBlank() &&
            kid.length <= 128 &&
            kid.none { it.isWhitespace() || it.code < 0x20 || it == '"' || it == '\\' }

    /**
     * Uma célula por linha: quebras de linha ASCII/Unicode (`\r\n`, `\r`, `\n`, `\u000B`, `\u000C`,
     * `\u0085`, `\u2028`, `\u2029`) viram espaço e demais controles C0/DEL/C1 (exceto `\t`) são
     * removidos; início de fórmula (`=`, `+`, `-`, `@`, `\t`, `\r`), mesmo após espaços Unicode,
     * BOM (`\uFEFF`) ou marcas invisíveis (`CharCategory.FORMAT`), ganha apóstrofo para evitar
     * CSV Formula Injection; delimitador real e aspas pedem aspas e dobram as aspas.
     */
    private fun csvCell(value: String, delimiter: Char): String {
        val rawClean = sanitizeCsvValue(value)
        val startsWithFormula =
            startsWithFormulaTrigger(value) || startsWithFormulaTrigger(rawClean)
        val clean = if (startsWithFormula) "'$rawClean" else rawClean
        return if (clean.contains(delimiter) || clean.contains('"')) {
            "\"${clean.replace("\"", "\"\"")}\""
        } else {
            clean
        }
    }

    private fun sanitizeCsvValue(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            when {
                ch == '\r' -> {
                    if (i + 1 < value.length && value[i + 1] == '\n') {
                        i++
                    }
                    out.append(' ')
                }
                ch == '\n' ||
                    ch == '\u000B' ||
                    ch == '\u000C' ||
                    ch == '\u0085' ||
                    ch == '\u2028' ||
                    ch == '\u2029' -> out.append(' ')
                ch == '\t' -> out.append(ch)
                ch < '\u0020' || ch == '\u007F' || ch in '\u0080'..'\u009F' -> Unit
                else -> out.append(ch)
            }
            i++
        }
        return out.toString()
    }

    private fun startsWithFormulaTrigger(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (!isIgnoredFormulaPrefix(cp)) {
                return cp <= 0xFFFF && cp.toChar() in FORMULA_TRIGGERS
            }
            i += Character.charCount(cp)
        }
        return false
    }

    private fun isIgnoredFormulaPrefix(codePoint: Int): Boolean {
        if (codePoint == '\t'.code || codePoint == '\r'.code) return false
        if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) return true
        if (codePoint == 0x00A0 ||
            codePoint == 0x180E ||
            codePoint == 0x2007 ||
            codePoint == 0x202F ||
            codePoint == 0x2800 ||
            codePoint == 0x3164 ||
            codePoint == 0xFEFF ||
            codePoint == 0xFFA0
        ) {
            return true
        }
        return Character.getType(codePoint) == Character.FORMAT.toInt()
    }

    companion object {
        const val PRIVATE_KEY_FILE = "chave-venda.pk8"
        const val KID_FILE = "chave-venda.kid"
        const val REGISTER_FILE = "registro.csv"
        const val REGISTER_BACKUP_FILE = "registro.csv.bak"
        const val CSV_HEADER = "data,cliente,codigo_aparelho,license_id,codigo_ativacao,tipo,vence"
        const val TYPE_PERMANENT = "permanente"
        const val TYPE_TRIAL = "teste"
        const val TYPE_MONTHLY = "mensal"
        const val TYPE_QUARTERLY = "trimestral"
        const val TYPE_SEMIANNUAL = "semestral"
        private val VALID_TYPES = setOf(TYPE_PERMANENT, TYPE_TRIAL, TYPE_MONTHLY, TYPE_QUARTERLY, TYPE_SEMIANNUAL)
        private val FORMULA_TRIGGERS = charArrayOf('=', '+', '-', '@', '\t', '\r')
        private val REGISTER_LOCKS = ConcurrentHashMap<Path, Any>()
        private const val UTF8_BOM = "\uFEFF"
        private const val LF_BYTE: Byte = 0x0A
        private const val CR_BYTE: Byte = 0x0D
        private const val MAX_KID_FILE_BYTES = 4096L
        private const val MAX_PRIVATE_KEY_FILE_BYTES = 4096L
    }
}
