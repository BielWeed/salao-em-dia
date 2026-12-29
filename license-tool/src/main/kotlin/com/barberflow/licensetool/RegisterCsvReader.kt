package com.barberflow.licensetool

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import java.util.Locale

/**
 * Leitor CSV em streaming para `registro.csv`, compartilhado por [PaidRegisterReader] e [TrialRegisterReader].
 *
 * - Quando a primeira linha não vazia contém cabeçalho com `codigo_ativacao` ou `token`
 *   (separador `,`, `;` ou `\t`, respeitando BOM UTF-8/UTF-16 e aspas RFC 4180 inclusive
 *   células multilinha), lê o token EXCLUSIVAMENTE da coluna de token — nunca varre `cliente`
 *   nem o restante da linha. Cabeçalho ambíguo (coluna repetida) ou aspas não fechadas no EOF
 *   falham fechados ([ScanOutcome.Unreadable]).
 * - Arquivos sem cabeçalho reconhecível (apenas para compatibilidade com formatos legados sem
 *   cabeçalho em testes): se uma linha tiver 5 ou mais colunas, lê apenas a coluna 4 (posição
 *   padrão de `codigo_ativacao` no `KeyVault`); linhas com 1 a 4 colunas fazem varredura nas células.
 */
internal object RegisterCsvReader {
    private const val MAX_FILE_BYTES = 16L * 1024 * 1024
    private const val MAX_LINE_CHARS = 200_000
    private const val MAX_TOKEN_CHARS = 16_384
    private const val READ_BUFFER_BYTES = 16 * 1024
    private const val KEY_VAULT_TOKEN_COLUMN_INDEX = 4
    private const val KEY_VAULT_MIN_COLUMNS = 5

    private val TOKEN_REGEX = Regex(
        "${TrialRegisterReader.TOKEN_PREFIX}[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+",
    )
    private val EXACT_TOKEN_REGEX = Regex(
        "^${TrialRegisterReader.TOKEN_PREFIX}[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+$",
    )

    sealed class ScanOutcome {
        object Missing : ScanOutcome()
        object Unreadable : ScanOutcome()
        data class Completed(val skippedLongLine: Boolean) : ScanOutcome()
    }

    sealed class DelimiterDetection {
        data class Found(val delimiter: Char) : DelimiterDetection()
        object None : DelimiterDetection()
        object Conflict : DelimiterDetection()
        object InvalidEncoding : DelimiterDetection()
        object LineTooLong : DelimiterDetection()
    }

    private enum class Mode { DETECTING, HEADER, HEADERLESS }

    fun scanTokens(
        file: Path,
        failOnLongLine: Boolean,
        failOnOversizedToken: Boolean,
        onToken: (String) -> Unit,
    ): ScanOutcome {
        val input = when (val opened = VaultFileSecurity.openRegularFileNoFollow(file, MAX_FILE_BYTES)) {
            RegularFileOpenResult.Missing -> return ScanOutcome.Missing
            RegularFileOpenResult.SymbolicLink,
            RegularFileOpenResult.NotRegular,
            RegularFileOpenResult.TooLarge,
            RegularFileOpenResult.Unreadable,
            -> return ScanOutcome.Unreadable
            is RegularFileOpenResult.Opened -> try {
                Channels.newInputStream(opened.channel)
            } catch (_: Exception) {
                try {
                    opened.channel.close()
                } catch (closeError: VirtualMachineError) {
                    throw closeError
                } catch (_: Throwable) {
                    // Falha ao fechar não deve esconder o retorno Unreadable.
                }
                return ScanOutcome.Unreadable
            } catch (t: Throwable) {
                try {
                    opened.channel.close()
                } catch (closeError: Throwable) {
                    t.addSuppressed(closeError)
                }
                throw t
            }
        }

        return try {
            input.use { stream ->
                val header = ByteArray(4)
                var headerLen = 0
                while (headerLen < 4) {
                    val read = stream.read(header, headerLen, 4 - headerLen)
                    if (read == -1) break
                    headerLen += read
                }

                // UTF-32LE (FF FE 00 00) e UTF-32BE (00 00 FE FF) não são suportados: falhar fechado.
                val isUtf32Le = headerLen == 4 &&
                    header[0] == 0xFF.toByte() &&
                    header[1] == 0xFE.toByte() &&
                    header[2] == 0x00.toByte() &&
                    header[3] == 0x00.toByte()
                val isUtf32Be = headerLen == 4 &&
                    header[0] == 0x00.toByte() &&
                    header[1] == 0x00.toByte() &&
                    header[2] == 0xFE.toByte() &&
                    header[3] == 0xFF.toByte()
                if (isUtf32Le || isUtf32Be) return ScanOutcome.Unreadable

                val utf16Charset = when {
                    headerLen >= 2 && header[0] == 0xFF.toByte() && header[1] == 0xFE.toByte() -> Charsets.UTF_16LE
                    headerLen >= 2 && header[0] == 0xFE.toByte() && header[1] == 0xFF.toByte() -> Charsets.UTF_16BE
                    else -> null
                }
                val state = ScannerState(
                    failOnLongLine = failOnLongLine,
                    failOnOversizedToken = failOnOversizedToken,
                    isUtf16 = utf16Charset != null,
                    onToken = onToken,
                )
                val ok = if (utf16Charset != null) {
                    scanUtf16(
                        stream = stream,
                        charset = utf16Charset,
                        initialBody = header,
                        initialOffset = 2,
                        initialLength = headerLen - 2,
                        totalInitialBytes = headerLen.toLong(),
                        state = state,
                    )
                } else {
                    scanRaw(stream, header, headerLen, state)
                }
                if (!ok || !state.finish()) ScanOutcome.Unreadable else ScanOutcome.Completed(state.skippedLongLine)
            }
        } catch (_: Exception) {
            ScanOutcome.Unreadable
        }
    }

    /**
     * Detecta o delimitador real de um `registro.csv` já aberto em [channel] usando exatamente as
     * mesmas regras de BOM, linhas em branco, diretiva `sep=` e contagem fora de aspas de [scanTokens].
     * Usa leituras posicionais para não alterar `channel.position()`.
     */
    fun detectDelimiter(
        channel: FileChannel,
        size: Long,
        isUtf16: Boolean,
        charset: Charset,
    ): DelimiterDetection {
        val detector = DelimiterDetector(isUtf16)
        if (!isUtf16) {
            val buffer = ByteBuffer.allocate(READ_BUFFER_BYTES)
            var pos = 0L
            while (pos < size) {
                buffer.clear()
                val remaining = size - pos
                if (remaining < buffer.capacity()) {
                    buffer.limit(remaining.toInt())
                }
                val read = channel.read(buffer, pos)
                if (read == -1) break
                if (read == 0) continue
                pos += read
                buffer.flip()
                while (buffer.hasRemaining()) {
                    val b = buffer.get()
                    if (b == 0.toByte()) continue
                    if (!detector.feed((b.toInt() and 0xFF).toChar())) {
                        return detector.finish()
                    }
                }
            }
            return detector.finish()
        }

        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        // Folga de 4 bytes preserva um surrogate alto (2 bytes) + 1 byte parcial do baixo entre leituras.
        val inBuf = ByteBuffer.allocate(READ_BUFFER_BYTES + 4)
        val outBuf = CharBuffer.allocate(READ_BUFFER_BYTES)
        var pos = 2L
        while (pos < size) {
            val remaining = size - pos
            val maxRead = minOf(inBuf.remaining().toLong(), remaining).toInt()
            if (maxRead <= 0) break
            val oldLimit = inBuf.limit()
            inBuf.limit(inBuf.position() + maxRead)
            val read = channel.read(inBuf, pos)
            inBuf.limit(oldLimit)
            if (read == -1) break
            if (read == 0) continue
            pos += read
            inBuf.flip()
            when (decodeIntoDetector(decoder, inBuf, outBuf, endOfInput = false, detector = detector)) {
                DetectorDecodeStatus.STOP -> return detector.finish()
                DetectorDecodeStatus.ERROR -> return DelimiterDetection.InvalidEncoding
                DetectorDecodeStatus.CONTINUE -> Unit
            }
            inBuf.compact()
        }

        inBuf.flip()
        when (decodeIntoDetector(decoder, inBuf, outBuf, endOfInput = true, detector = detector)) {
            DetectorDecodeStatus.STOP -> return detector.finish()
            DetectorDecodeStatus.ERROR -> return DelimiterDetection.InvalidEncoding
            DetectorDecodeStatus.CONTINUE -> Unit
        }
        while (true) {
            outBuf.clear()
            val flushResult = decoder.flush(outBuf)
            outBuf.flip()
            if (!feedCharBufferIntoDetector(outBuf, detector)) return detector.finish()
            if (flushResult.isError) return DelimiterDetection.InvalidEncoding
            if (flushResult.isUnderflow) break
        }
        return detector.finish()
    }

    private enum class DetectorDecodeStatus { CONTINUE, STOP, ERROR }

    private fun decodeIntoDetector(
        decoder: CharsetDecoder,
        inBuf: ByteBuffer,
        outBuf: CharBuffer,
        endOfInput: Boolean,
        detector: DelimiterDetector,
    ): DetectorDecodeStatus {
        while (true) {
            outBuf.clear()
            val result = decoder.decode(inBuf, outBuf, endOfInput)
            outBuf.flip()
            if (!feedCharBufferIntoDetector(outBuf, detector)) return DetectorDecodeStatus.STOP
            if (result.isError) return DetectorDecodeStatus.ERROR
            if (result.isUnderflow) return DetectorDecodeStatus.CONTINUE
        }
    }

    private fun feedCharBufferIntoDetector(outBuf: CharBuffer, detector: DelimiterDetector): Boolean {
        val chars = outBuf.array()
        val end = outBuf.limit()
        for (i in outBuf.position() until end) {
            if (!detector.feed(chars[i])) return false
        }
        outBuf.position(end)
        return true
    }

    private class DelimiterDetector(
        private val isUtf16: Boolean,
    ) {
        private var declaredDelimiter: Char? = null
        private var detectedDelimiter: Char? = null
        private var conflict = false
        private var exceededLineLimit = false
        private var skipNextLf = false
        private val line = StringBuilder()

        fun feed(ch: Char): Boolean {
            if (skipNextLf) {
                skipNextLf = false
                if (ch == '\n') return true
            }
            if (ch == '\r' || ch == '\n') {
                if (ch == '\r') skipNextLf = true
                if (line.isNotEmpty()) {
                    val content = line.toString()
                    line.setLength(0)
                    return handleLine(content)
                }
                return true
            }
            if (line.length >= MAX_LINE_CHARS) {
                exceededLineLimit = true
                line.setLength(0)
                return false
            }
            line.append(ch)
            return true
        }

        fun finish(): DelimiterDetection {
            if (!conflict && !exceededLineLimit && line.isNotEmpty()) {
                val content = line.toString()
                line.setLength(0)
                handleLine(content)
            }
            return when {
                conflict -> DelimiterDetection.Conflict
                exceededLineLimit -> DelimiterDetection.LineTooLong
                declaredDelimiter != null -> DelimiterDetection.Found(declaredDelimiter!!)
                detectedDelimiter != null -> DelimiterDetection.Found(detectedDelimiter!!)
                else -> DelimiterDetection.None
            }
        }

        private fun handleLine(rawLine: String): Boolean {
            val clean = if (isUtf16) rawLine else stripRawBom(rawLine)
            if (clean.isBlank()) return true
            val sep = parseSepDirective(clean)
            if (sep != null) {
                if (declaredDelimiter != null && declaredDelimiter != sep) {
                    conflict = true
                    return false
                }
                declaredDelimiter = sep
                return true
            }
            detectedDelimiter = declaredDelimiter ?: detectDelimiter(clean)
            return false
        }
    }

    private fun scanRaw(
        stream: InputStream,
        header: ByteArray,
        headerLen: Int,
        state: ScannerState,
    ): Boolean {
        for (i in 0 until headerLen) {
            val b = header[i]
            if (b == 0.toByte()) continue
            if (!state.feed((b.toInt() and 0xFF).toChar())) return false
        }
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var totalBytes = headerLen.toLong()
        while (true) {
            val read = stream.read(buffer)
            if (read == -1) break
            totalBytes += read
            if (totalBytes > MAX_FILE_BYTES) return false
            for (i in 0 until read) {
                val b = buffer[i]
                if (b == 0.toByte()) continue
                if (!state.feed((b.toInt() and 0xFF).toChar())) return false
            }
        }
        return true
    }

    private fun scanUtf16(
        stream: InputStream,
        charset: Charset,
        initialBody: ByteArray,
        initialOffset: Int,
        initialLength: Int,
        totalInitialBytes: Long,
        state: ScannerState,
    ): Boolean {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        // Folga de 4 bytes preserva um surrogate alto (2 bytes) + 1 byte parcial do baixo entre leituras.
        val inBuf = ByteBuffer.allocate(READ_BUFFER_BYTES + 4)
        if (initialLength > 0) {
            inBuf.put(initialBody, initialOffset, initialLength)
        }
        val outBuf = CharBuffer.allocate(READ_BUFFER_BYTES)
        var totalBytes = totalInitialBytes

        while (true) {
            val read = stream.read(inBuf.array(), inBuf.position(), inBuf.remaining())
            if (read == -1) break
            if (read == 0) continue
            totalBytes += read
            if (totalBytes > MAX_FILE_BYTES) return false
            inBuf.position(inBuf.position() + read)
            inBuf.flip()
            if (!decodeIntoState(decoder, inBuf, outBuf, endOfInput = false, state = state)) {
                return false
            }
            inBuf.compact()
        }

        inBuf.flip()
        if (!decodeIntoState(decoder, inBuf, outBuf, endOfInput = true, state = state)) {
            return false
        }
        while (true) {
            outBuf.clear()
            val flushResult = decoder.flush(outBuf)
            outBuf.flip()
            if (!feedCharBuffer(outBuf, state)) return false
            if (flushResult.isError) return false
            if (flushResult.isUnderflow) break
        }
        return true
    }

    private fun decodeIntoState(
        decoder: CharsetDecoder,
        inBuf: ByteBuffer,
        outBuf: CharBuffer,
        endOfInput: Boolean,
        state: ScannerState,
    ): Boolean {
        while (true) {
            outBuf.clear()
            val result = decoder.decode(inBuf, outBuf, endOfInput)
            outBuf.flip()
            if (!feedCharBuffer(outBuf, state)) return false
            if (result.isError) return false
            if (result.isUnderflow) return true
        }
    }

    private fun feedCharBuffer(outBuf: CharBuffer, state: ScannerState): Boolean {
        val chars = outBuf.array()
        val end = outBuf.limit()
        for (i in outBuf.position() until end) {
            if (!state.feed(chars[i])) return false
        }
        outBuf.position(end)
        return true
    }

    private class ScannerState(
        private val failOnLongLine: Boolean,
        private val failOnOversizedToken: Boolean,
        private val isUtf16: Boolean,
        private val onToken: (String) -> Unit,
    ) {
        private var mode = Mode.DETECTING
        private var delimiter: Char? = null
        private var tokenColIndex = -1
        private var skipNextLf = false
        var skippedLongLine = false
            private set

        // Fase DETECTING / HEADERLESS (linhas físicas).
        private val line = StringBuilder()
        private var inLongLine = false

        // Fase HEADER (registros lógicos RFC 4180).
        private var inQuotes = false
        private var pendingQuote = false
        private var atFieldStart = true
        private var cellIndex = 0
        private var rowChars = 0
        private var rowLong = false
        private val tokenCell = StringBuilder()
        private var tokenCellOverflow = false

        fun feed(ch: Char): Boolean {
            if (mode == Mode.HEADER) {
                return feedHeader(ch)
            }
            if (skipNextLf) {
                skipNextLf = false
                if (ch == '\n') return true
            }
            if (ch == '\r' || ch == '\n') {
                if (ch == '\r') skipNextLf = true
                if (!inLongLine && line.isNotEmpty()) {
                    val content = line.toString()
                    line.setLength(0)
                    if (!handlePhysicalLine(content)) return false
                }
                inLongLine = false
                return true
            }
            if (inLongLine) return true
            if (line.length >= MAX_LINE_CHARS) {
                if (failOnLongLine) return false
                skippedLongLine = true
                inLongLine = true
                line.setLength(0)
                return true
            }
            line.append(ch)
            return true
        }

        fun finish(): Boolean {
            if (mode == Mode.HEADER) {
                if (pendingQuote) {
                    inQuotes = false
                    pendingQuote = false
                }
                if (inQuotes) return false
                if (!rowLong && rowChars > 0) {
                    return evaluateTokenCell()
                }
                return true
            }
            if (!inLongLine && line.isNotEmpty()) {
                val content = line.toString()
                line.setLength(0)
                return handlePhysicalLine(content)
            }
            return true
        }

        private fun handlePhysicalLine(rawLine: String): Boolean {
            if (mode == Mode.DETECTING) {
                val clean = if (isUtf16) rawLine else stripRawBom(rawLine)
                if (clean.isBlank()) return true
                val declaredDelimiter = parseSepDirective(clean)
                if (declaredDelimiter != null) {
                    if (delimiter != null && delimiter != declaredDelimiter) return false
                    delimiter = declaredDelimiter
                    return true
                }
                val detected = delimiter ?: detectDelimiter(clean)
                delimiter = detected
                if (detected != null) {
                    val headerCells = parseCsvLine(clean, detected)?.map { it.trim().lowercase(Locale.ROOT) }
                        ?: return false
                    val primary = headerCells.indices.filter { headerCells[it] == "codigo_ativacao" }
                    val fallback = headerCells.indices.filter { headerCells[it] == "token" }
                    when {
                        primary.size > 1 -> return false
                        primary.size == 1 -> {
                            tokenColIndex = primary[0]
                            mode = Mode.HEADER
                            return true
                        }
                        fallback.size > 1 -> return false
                        fallback.size == 1 -> {
                            tokenColIndex = fallback[0]
                            mode = Mode.HEADER
                            return true
                        }
                    }
                }
                mode = Mode.HEADERLESS
                return processHeaderlessLine(clean)
            }
            return processHeaderlessLine(rawLine)
        }

        private fun feedHeader(ch: Char): Boolean {
            if (skipNextLf) {
                skipNextLf = false
                if (!inQuotes && ch == '\n') return true
            }
            if (pendingQuote) {
                if (ch == '"') {
                    pendingQuote = false
                    return appendHeaderChar('"')
                }
                inQuotes = false
                pendingQuote = false
            }
            if (inQuotes) {
                if (ch == '"') {
                    pendingQuote = true
                    return true
                }
                return appendHeaderChar(ch)
            }
            return when {
                ch == '\r' || ch == '\n' -> {
                    if (ch == '\r') skipNextLf = true
                    val ok = if (!rowLong && rowChars > 0) evaluateTokenCell() else true
                    resetHeaderRow()
                    ok
                }
                ch == delimiter -> {
                    rowChars++
                    if (rowChars > MAX_LINE_CHARS) {
                        if (failOnLongLine) return false
                        skippedLongLine = true
                        rowLong = true
                        tokenCell.setLength(0)
                    }
                    cellIndex++
                    atFieldStart = true
                    true
                }
                ch == '"' && atFieldStart -> {
                    rowChars++
                    if (rowChars > MAX_LINE_CHARS) {
                        if (failOnLongLine) return false
                        skippedLongLine = true
                        rowLong = true
                        tokenCell.setLength(0)
                    }
                    inQuotes = true
                    atFieldStart = false
                    true
                }
                else -> {
                    atFieldStart = false
                    appendHeaderChar(ch)
                }
            }
        }

        private fun appendHeaderChar(ch: Char): Boolean {
            rowChars++
            if (rowChars > MAX_LINE_CHARS) {
                if (failOnLongLine) return false
                skippedLongLine = true
                rowLong = true
                tokenCell.setLength(0)
                return true
            }
            if (!rowLong && cellIndex == tokenColIndex) {
                if (tokenCell.isEmpty() && ch.isWhitespace()) return true
                if (tokenCell.length <= MAX_TOKEN_CHARS) {
                    tokenCell.append(ch)
                } else if (!ch.isWhitespace()) {
                    tokenCellOverflow = true
                }
            }
            return true
        }

        private fun resetHeaderRow() {
            inQuotes = false
            pendingQuote = false
            atFieldStart = true
            cellIndex = 0
            rowChars = 0
            rowLong = false
            tokenCell.setLength(0)
            tokenCellOverflow = false
        }

        private fun evaluateTokenCell(): Boolean {
            val candidate = tokenCell.toString().trimEnd()
            if (tokenCellOverflow || candidate.length > MAX_TOKEN_CHARS) {
                if (failOnOversizedToken && candidate.startsWith(TrialRegisterReader.TOKEN_PREFIX)) {
                    return false
                }
                return true
            }
            if (candidate.isNotEmpty() && EXACT_TOKEN_REGEX.matches(candidate)) {
                onToken(candidate)
            }
            return true
        }

        private fun processHeaderlessLine(text: String): Boolean {
            val delim = delimiter
            if (delim != null) {
                val cells = parseCsvLine(text, delim) ?: return false
                if (cells.size >= KEY_VAULT_MIN_COLUMNS) {
                    val candidate = cells[KEY_VAULT_TOKEN_COLUMN_INDEX].trim()
                    if (candidate.length > MAX_TOKEN_CHARS) {
                        if (failOnOversizedToken && candidate.startsWith(TrialRegisterReader.TOKEN_PREFIX)) {
                            return false
                        }
                        return true
                    }
                    if (EXACT_TOKEN_REGEX.matches(candidate)) {
                        onToken(candidate)
                    }
                    return true
                }
                for (cell in cells) {
                    if (!scanRegexInText(cell)) return false
                }
                return true
            }
            return scanRegexInText(text)
        }

        private fun scanRegexInText(text: String): Boolean {
            for (match in TOKEN_REGEX.findAll(text)) {
                val token = match.value
                if (token.length > MAX_TOKEN_CHARS) {
                    if (failOnOversizedToken) return false
                    continue
                }
                onToken(token)
            }
            return true
        }
    }

    fun parseSepDirective(clean: String): Char? {
        // trim() removeria '\t' (whitespace), impedindo reconhecer "sep=\t".
        val normalized = clean.trimStart().trimEnd(' ').lowercase(Locale.ROOT)
        return when (normalized) {
            "sep=," -> ','
            "sep=;" -> ';'
            "sep=\t" -> '\t'
            else -> null
        }
    }

    fun stripRawBom(value: String): String = when {
        value.startsWith("\u00EF\u00BB\u00BF") -> value.substring(3)
        value.startsWith("\u00FF\u00FE") -> value.substring(2)
        value.startsWith("\u00FE\u00FF") -> value.substring(2)
        else -> value
    }

    fun detectDelimiter(line: String): Char? {
        var commas = 0
        var semicolons = 0
        var tabs = 0
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' && inQuotes && i + 1 < line.length && line[i + 1] == '"' -> i++
                ch == '"' -> inQuotes = !inQuotes
                !inQuotes && ch == ',' -> commas++
                !inQuotes && ch == ';' -> semicolons++
                !inQuotes && ch == '\t' -> tabs++
            }
            i++
        }
        val best = maxOf(commas, semicolons, tabs)
        if (best == 0) return null
        return when (best) {
            commas -> ','
            semicolons -> ';'
            else -> '\t'
        }
    }

    private fun parseCsvLine(line: String, delimiter: Char): List<String>? {
        val cells = ArrayList<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var atFieldStart = true
        var pendingQuote = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (pendingQuote) {
                if (ch == '"') {
                    cell.append('"')
                    pendingQuote = false
                    i++
                    continue
                }
                inQuotes = false
                pendingQuote = false
            }
            when {
                inQuotes && ch == '"' -> pendingQuote = true
                inQuotes -> cell.append(ch)
                ch == '"' && atFieldStart -> {
                    inQuotes = true
                    atFieldStart = false
                }
                ch == delimiter -> {
                    cells.add(cell.toString())
                    cell.setLength(0)
                    atFieldStart = true
                }
                else -> {
                    atFieldStart = false
                    cell.append(ch)
                }
            }
            i++
        }
        if (pendingQuote) {
            inQuotes = false
            pendingQuote = false
        }
        if (inQuotes) return null
        cells.add(cell.toString())
        return cells
    }
}
