package com.barberflow.licensetool

/**
 * Parser e serializador JSON (RFC 8259) enxuto, sem dependências externas,
 * com recusa explícita de chaves duplicadas, caracteres de controle e lixo no final.
 */
internal object SimpleJson {
    private const val MAX_DEPTH = 32

    fun parseObject(json: String): LinkedHashMap<String, Any?> {
        val value = parse(json)
        @Suppress("UNCHECKED_CAST")
        return value as? LinkedHashMap<String, Any?>
            ?: throw IllegalArgumentException("Esperado objeto JSON.")
    }

    fun parse(json: String): Any? {
        val parser = Parser(json)
        val value = parser.readValue(depth = 0)
        parser.skipWhitespace()
        if (!parser.isAtEnd()) {
            throw IllegalArgumentException("Conteúdo inesperado no final do JSON.")
        }
        return value
    }

    fun escapeString(value: String): String = buildString(value.length + 2) {
        append('"')
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch == '\b' -> append("\\b")
                ch == '\u000C' -> append("\\f")
                ch == '\n' -> append("\\n")
                ch == '\r' -> append("\\r")
                ch == '\t' -> append("\\t")
                ch.isHighSurrogate() -> {
                    if (i + 1 >= value.length || !value[i + 1].isLowSurrogate()) {
                        throw IllegalArgumentException("String contém surrogate UTF-16 desemparelhado.")
                    }
                    append(ch)
                    append(value[i + 1])
                    i++
                }
                ch.isLowSurrogate() -> {
                    throw IllegalArgumentException("String contém surrogate UTF-16 desemparelhado.")
                }
                ch.code < 0x20 -> {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                }
                else -> append(ch)
            }
            i++
        }
        append('"')
    }

    private class Parser(private val input: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= input.length

        fun skipWhitespace() {
            while (pos < input.length) {
                when (input[pos]) {
                    ' ', '\t', '\n', '\r' -> pos++
                    else -> return
                }
            }
        }

        fun readValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) {
                throw IllegalArgumentException("JSON aninhado demais.")
            }
            skipWhitespace()
            if (isAtEnd()) throw IllegalArgumentException("JSON inesperado: fim do texto.")
            return when (val ch = input[pos]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> throw IllegalArgumentException("Caractere JSON inesperado: '$ch'.")
            }
        }

        private fun readObject(depth: Int): LinkedHashMap<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!isAtEnd() && input[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (isAtEnd() || input[pos] != '"') {
                    throw IllegalArgumentException("Esperada chave string no objeto JSON.")
                }
                val key = readString()
                if (map.containsKey(key)) {
                    throw IllegalArgumentException("Chave duplicada no JSON: '$key'.")
                }
                skipWhitespace()
                expect(':')
                val value = readValue(depth)
                map[key] = value
                skipWhitespace()
                if (isAtEnd()) throw IllegalArgumentException("Objeto JSON não fechado.")
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Esperado ',' ou '}' no objeto JSON.")
                }
            }
        }

        private fun readArray(depth: Int): ArrayList<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (!isAtEnd() && input[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(readValue(depth))
                skipWhitespace()
                if (isAtEnd()) throw IllegalArgumentException("Lista JSON não fechada.")
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Esperado ',' ou ']' na lista JSON.")
                }
            }
        }

        private fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (isAtEnd()) throw IllegalArgumentException("Escape JSON incompleto.")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val unit = readUnicodeEscape()
                                when {
                                    unit.isHighSurrogate() -> {
                                        if (pos + 2 > input.length || input[pos] != '\\' || input[pos + 1] != 'u') {
                                            throw IllegalArgumentException("Surrogate alto JSON sem surrogate baixo seguinte.")
                                        }
                                        pos += 2
                                        val low = readUnicodeEscape()
                                        if (!low.isLowSurrogate()) {
                                            throw IllegalArgumentException("Surrogate alto JSON seguido de código inválido.")
                                        }
                                        sb.append(unit)
                                        sb.append(low)
                                    }
                                    unit.isLowSurrogate() -> {
                                        throw IllegalArgumentException("Surrogate baixo JSON isolado.")
                                    }
                                    else -> sb.append(unit)
                                }
                            }
                            else -> throw IllegalArgumentException("Escape JSON inválido: \\$esc.")
                        }
                    }
                    ch.code < 0x20 -> throw IllegalArgumentException("Caractere de controle não escapado em string JSON.")
                    ch.isHighSurrogate() -> {
                        if (isAtEnd() || !input[pos].isLowSurrogate()) {
                            throw IllegalArgumentException("Surrogate alto JSON sem surrogate baixo seguinte.")
                        }
                        sb.append(ch)
                        sb.append(input[pos++])
                    }
                    ch.isLowSurrogate() -> {
                        throw IllegalArgumentException("Surrogate baixo JSON isolado.")
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("String JSON não fechada.")
        }

        private fun readUnicodeEscape(): Char {
            if (pos + 4 > input.length) {
                throw IllegalArgumentException("Escape unicode JSON incompleto.")
            }
            val hex = input.substring(pos, pos + 4)
            if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                throw IllegalArgumentException("Escape unicode JSON inválido: \\u$hex.")
            }
            val codeUnit = hex.toInt(16)
            pos += 4
            return codeUnit.toChar()
        }

        private fun readLiteral(literal: String, result: Any?): Any? {
            if (!input.startsWith(literal, pos)) {
                throw IllegalArgumentException("Literal JSON inválido.")
            }
            pos += literal.length
            return result
        }

        private fun readNumber(): Number {
            val start = pos
            if (input[pos] == '-') pos++
            if (isAtEnd()) throw IllegalArgumentException("Número JSON inválido.")
            if (input[pos] == '0') {
                pos++
                if (!isAtEnd() && input[pos] in '0'..'9') {
                    throw IllegalArgumentException("Número JSON com zero à esquerda inválido.")
                }
            } else if (input[pos] in '1'..'9') {
                while (!isAtEnd() && input[pos] in '0'..'9') pos++
            } else {
                throw IllegalArgumentException("Número JSON inválido.")
            }

            var isFloating = false
            if (!isAtEnd() && input[pos] == '.') {
                isFloating = true
                pos++
                if (isAtEnd() || input[pos] !in '0'..'9') {
                    throw IllegalArgumentException("Fração JSON inválida.")
                }
                while (!isAtEnd() && input[pos] in '0'..'9') pos++
            }
            if (!isAtEnd() && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloating = true
                pos++
                if (!isAtEnd() && (input[pos] == '+' || input[pos] == '-')) pos++
                if (isAtEnd() || input[pos] !in '0'..'9') {
                    throw IllegalArgumentException("Expoente JSON inválido.")
                }
                while (!isAtEnd() && input[pos] in '0'..'9') pos++
            }

            val raw = input.substring(start, pos)
            return if (isFloating) {
                raw.toDoubleOrNull()?.takeIf { it.isFinite() }
                    ?: throw IllegalArgumentException("Número decimal JSON inválido.")
            } else {
                raw.toLongOrNull()
                    ?: throw IllegalArgumentException("Inteiro JSON fora da faixa suportada.")
            }
        }

        private fun expect(expected: Char) {
            if (isAtEnd() || input[pos] != expected) {
                throw IllegalArgumentException("Esperado '$expected' no JSON.")
            }
            pos++
        }
    }
}
