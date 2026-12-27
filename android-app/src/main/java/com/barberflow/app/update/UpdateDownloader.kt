package com.barberflow.app.update

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/** Progresso do download do APK; [totalBytes] é `null` quando o servidor não informa Content-Length. */
data class DownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long?,
)

enum class UpdateDownloadFailure {
    INVALID_URL,
    TOO_MANY_REDIRECTS,
    HTTP_ERROR,
    TOO_LARGE,
    TIMEOUT,
    HASH_MISMATCH,
    STORAGE_ERROR,
    NETWORK_ERROR,
    CANCELLED,
}

class UpdateDownloadException(
    val failure: UpdateDownloadFailure,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Baixa o APK de atualização apenas por HTTPS, seguindo manualmente até 5 redirecionamentos HTTPS,
 * com teto de 150 MB, prazo total de 10 minutos, verificação SHA-256 em streaming (comparação em tempo constante)
 * e escrita em arquivo temporário `.part` que é apagado em qualquer falha.
 */
class UpdateDownloader(
    private val updatesDir: File,
    private val open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
    private val nowNanos: () -> Long = System::nanoTime,
    private val maxBytes: Long = MAX_APK_BYTES,
    private val deadlineNanos: Long = DOWNLOAD_DEADLINE_NANOS,
    private val openOutput: (File) -> OutputStream = { FileOutputStream(it) },
) {
    fun download(
        update: VerifiedUpdate,
        onProgress: (DownloadProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): File {
        if (update.versionCode <= 0) {
            throw UpdateDownloadException(UpdateDownloadFailure.INVALID_URL, "Invalid update versionCode")
        }
        val expectedHash = parseSha256Hex(update.sha256)
            ?: throw UpdateDownloadException(UpdateDownloadFailure.HASH_MISMATCH, "Invalid expected SHA-256")
        var currentUri = validateDownloadUri(update.downloadUrl, maxLength = MAX_INITIAL_URL_LENGTH)

        if (!updatesDir.isDirectory && !updatesDir.mkdirs() && !updatesDir.isDirectory) {
            throw UpdateDownloadException(UpdateDownloadFailure.STORAGE_ERROR, "Could not create updates directory")
        }

        val partFile = File(updatesDir, "${update.versionCode}.apk.part")
        val finalFile = File(updatesDir, "${update.versionCode}.apk")
        partFile.delete()

        val started = nowNanos()
        var redirects = 0

        try {
            while (true) {
                ensureActiveAndWithinDeadline(started, isCancelled)
                val connection = open(URL(currentUri.toASCIIString()))
                try {
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = CONNECT_TIMEOUT_MS
                    connection.readTimeout = READ_TIMEOUT_MS
                    connection.requestMethod = "GET"
                    connection.useCaches = false
                    connection.setRequestProperty("Accept", "application/octet-stream")
                    connection.setRequestProperty("Accept-Encoding", "identity")
                    connection.setRequestProperty("User-Agent", USER_AGENT)

                    val code = connection.responseCode
                    ensureActiveAndWithinDeadline(started, isCancelled)

                    if (code in REDIRECT_CODES) {
                        if (redirects >= MAX_REDIRECTS) {
                            throw UpdateDownloadException(
                                UpdateDownloadFailure.TOO_MANY_REDIRECTS,
                                "Exceeded maximum of $MAX_REDIRECTS redirects",
                            )
                        }
                        val location = connection.getHeaderField("Location")
                        currentUri = resolveRedirectUri(currentUri, location)
                        redirects += 1
                        continue
                    }

                    if (code != 200) {
                        throw UpdateDownloadException(UpdateDownloadFailure.HTTP_ERROR, "Unexpected HTTP status $code")
                    }

                    val declaredLength = connection.contentLengthLong
                    if (declaredLength > maxBytes) {
                        throw UpdateDownloadException(UpdateDownloadFailure.TOO_LARGE, "Declared APK size exceeds limit")
                    }
                    if (declaredLength == 0L) {
                        throw UpdateDownloadException(UpdateDownloadFailure.NETWORK_ERROR, "Empty APK response")
                    }
                    val totalBytes = declaredLength.takeIf { it > 0L }

                    val digest = MessageDigest.getInstance("SHA-256")
                    var downloaded = 0L

                    connection.inputStream.use { input ->
                        val output = try {
                            openOutput(partFile)
                        } catch (e: IOException) {
                            if (e is UpdateDownloadException) throw e
                            throw UpdateDownloadException(
                                UpdateDownloadFailure.STORAGE_ERROR,
                                "Could not open temporary APK file",
                                e,
                            )
                        }
                        var primaryFailure: Throwable? = null
                        try {
                            val buffer = ByteArray(BUFFER_SIZE)
                            while (true) {
                                ensureActiveAndWithinDeadline(started, isCancelled)
                                val count = input.read(buffer)
                                ensureActiveAndWithinDeadline(started, isCancelled)
                                if (count == -1) break
                                if (count == 0) continue
                                downloaded += count
                                if (downloaded > maxBytes) {
                                    throw UpdateDownloadException(
                                        UpdateDownloadFailure.TOO_LARGE,
                                        "APK stream exceeded $maxBytes bytes",
                                    )
                                }
                                digest.update(buffer, 0, count)
                                try {
                                    output.write(buffer, 0, count)
                                } catch (e: IOException) {
                                    if (e is UpdateDownloadException) throw e
                                    throw UpdateDownloadException(
                                        UpdateDownloadFailure.STORAGE_ERROR,
                                        "Failed to write downloaded APK",
                                        e,
                                    )
                                }
                                onProgress(DownloadProgress(bytesDownloaded = downloaded, totalBytes = totalBytes))
                            }
                            try {
                                output.flush()
                            } catch (e: IOException) {
                                if (e is UpdateDownloadException) throw e
                                throw UpdateDownloadException(
                                    UpdateDownloadFailure.STORAGE_ERROR,
                                    "Failed to flush downloaded APK",
                                    e,
                                )
                            }
                        } catch (t: Throwable) {
                            primaryFailure = t
                            throw t
                        } finally {
                            val failure = primaryFailure
                            try {
                                output.close()
                            } catch (closeError: IOException) {
                                if (failure == null) {
                                    if (closeError is UpdateDownloadException) throw closeError
                                    throw UpdateDownloadException(
                                        UpdateDownloadFailure.STORAGE_ERROR,
                                        "Failed to close downloaded APK",
                                        closeError,
                                    )
                                } else {
                                    failure.addSuppressed(closeError)
                                }
                            } catch (closeError: Throwable) {
                                if (failure == null) {
                                    throw closeError
                                } else {
                                    failure.addSuppressed(closeError)
                                }
                            }
                        }
                    }

                    if (downloaded <= 0L) {
                        throw UpdateDownloadException(UpdateDownloadFailure.NETWORK_ERROR, "Empty APK stream")
                    }
                    if (totalBytes != null && downloaded != totalBytes) {
                        throw UpdateDownloadException(
                            UpdateDownloadFailure.NETWORK_ERROR,
                            "Incomplete APK download ($downloaded of $totalBytes bytes)",
                        )
                    }

                    val actualHash = digest.digest()
                    if (!constantTimeEquals(actualHash, expectedHash)) {
                        throw UpdateDownloadException(UpdateDownloadFailure.HASH_MISMATCH, "APK SHA-256 mismatch")
                    }

                    moveIntoPlace(partFile, finalFile)
                    return finalFile
                } finally {
                    connection.disconnect()
                }
            }
        } catch (t: Throwable) {
            partFile.delete()
            if (t is UpdateDownloadException) throw t
            if (t is SocketTimeoutException) {
                throw UpdateDownloadException(UpdateDownloadFailure.TIMEOUT, "Download socket timeout", t)
            }
            if (t is IOException) {
                throw UpdateDownloadException(UpdateDownloadFailure.NETWORK_ERROR, "Download I/O error", t)
            }
            if (t is AssertionError) {
                throw UpdateDownloadException(UpdateDownloadFailure.NETWORK_ERROR, "Download HTTPS assertion error", t)
            }
            throw t
        }
    }

    private fun ensureActiveAndWithinDeadline(started: Long, isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw UpdateDownloadException(UpdateDownloadFailure.CANCELLED, "Download cancelled")
        }
        val elapsed = nowNanos() - started
        if (elapsed > deadlineNanos) {
            throw UpdateDownloadException(UpdateDownloadFailure.TIMEOUT, "Download deadline exceeded")
        }
    }

    private fun moveIntoPlace(partFile: File, finalFile: File) {
        try {
            Files.move(
                partFile.toPath(),
                finalFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            return
        } catch (_: Exception) {
            // Fall through to standard replace move.
        }
        try {
            Files.move(
                partFile.toPath(),
                finalFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
            return
        } catch (_: Exception) {
            // Fall through to File.renameTo.
        }
        if (finalFile.exists()) finalFile.delete()
        if (!partFile.renameTo(finalFile)) {
            throw UpdateDownloadException(UpdateDownloadFailure.STORAGE_ERROR, "Could not rename downloaded APK")
        }
    }

    companion object {
        const val MAX_APK_BYTES: Long = 150L * 1024L * 1024L
        const val MAX_REDIRECTS: Int = 5
        const val DOWNLOAD_DEADLINE_NANOS: Long = 10L * 60L * 1_000_000_000L
        const val CONNECT_TIMEOUT_MS: Int = 15_000
        const val READ_TIMEOUT_MS: Int = 30_000
        const val USER_AGENT: String = "SalaoEmDia"

        private const val BUFFER_SIZE: Int = 16 * 1024
        private const val MAX_INITIAL_URL_LENGTH: Int = 2048
        private const val MAX_REDIRECT_URL_LENGTH: Int = 4096
        private val REDIRECT_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)
        private val ALLOWED_PORTS: Set<Int> = setOf(-1, 443)

        internal fun validateDownloadUri(rawUrl: String, maxLength: Int = MAX_REDIRECT_URL_LENGTH): URI {
            if (rawUrl.isEmpty() || rawUrl.length > maxLength || rawUrl.any { it.isWhitespace() || it.code < 32 }) {
                throw UpdateDownloadException(UpdateDownloadFailure.INVALID_URL, "Invalid download URL")
            }
            val uri = try {
                URI(rawUrl)
            } catch (e: Exception) {
                throw UpdateDownloadException(UpdateDownloadFailure.INVALID_URL, "Malformed download URL", e)
            }
            val valid = uri.scheme != null &&
                uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null &&
                uri.rawUserInfo == null &&
                !uri.rawAuthority.orEmpty().contains('@') &&
                uri.fragment == null &&
                uri.rawFragment == null &&
                uri.port in ALLOWED_PORTS
            if (!valid) {
                throw UpdateDownloadException(
                    UpdateDownloadFailure.INVALID_URL,
                    "Download URL must use HTTPS on standard port without userinfo or fragment",
                )
            }
            if (isBlockedDownloadHost(uri.host)) {
                throw UpdateDownloadException(
                    UpdateDownloadFailure.INVALID_URL,
                    "Download URL host is not allowed",
                )
            }
            return uri
        }

        private fun isBlockedDownloadHost(rawHost: String): Boolean {
            val trimmed = rawHost.trim()
            if (trimmed.isEmpty()) return true
            val isBracketed = trimmed.startsWith("[") || trimmed.endsWith("]")
            if (isBracketed) {
                if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return true
                val ipv6 = parseIpv6Literal(trimmed.substring(1, trimmed.length - 1)) ?: return true
                return isBlockedIpv6(ipv6)
            }
            val host = trimmed.trimEnd('.').lowercase(Locale.ROOT)
            if (host.isEmpty()) return true
            if (host == "localhost" ||
                host.endsWith(".localhost") ||
                host == "local" ||
                host.endsWith(".local")
            ) {
                return true
            }
            val ipv4 = parseIpv4Literal(host)
            if (ipv4 != null) {
                return isBlockedIpv4(ipv4)
            }
            return false
        }

        private fun isBlockedIpv4(bytes: ByteArray): Boolean {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            return when {
                b0 == 0 -> true // 0.0.0.0/8 (unspecified / local host)
                b0 == 10 -> true // 10.0.0.0/8 (RFC 1918)
                b0 == 100 && b1 in 64..127 -> true // 100.64.0.0/10 (CGNAT RFC 6598)
                b0 == 127 -> true // 127.0.0.0/8 (loopback)
                b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 (link-local / metadata)
                b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12 (RFC 1918)
                b0 == 192 && b1 == 0 && b2 == 0 -> true // 192.0.0.0/24 (IETF protocol assignments)
                b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 (RFC 1918)
                b0 == 198 && b1 in 18..19 -> true // 198.18.0.0/15 (benchmarking)
                b0 in 224..239 -> true // 224.0.0.0/4 (multicast)
                b0 >= 240 -> true // 240.0.0.0/4 (reserved / broadcast)
                else -> false
            }
        }

        private fun isBlockedIpv6(bytes: ByteArray): Boolean {
            val allZero = bytes.all { it == 0.toByte() }
            if (allZero) return true // ::
            val isLoopback = (0 until 15).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()
            if (isLoopback) return true // ::1
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            val b4 = bytes[4].toInt() and 0xFF
            val b5 = bytes[5].toInt() and 0xFF
            if (b0 == 0x01 && b1 == 0x00 && (2 until 8).all { bytes[it] == 0.toByte() }) return true // 100::/64 (discard)
            if (b0 == 0x20 && b1 == 0x02) return true // 2002::/16 (6to4)
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) {
                if ((4 until 12).all { bytes[it] == 0.toByte() }) return true // 64:ff9b::/96 (NAT64 well-known)
                if (b4 == 0x00 && b5 == 0x01) return true // 64:ff9b:1::/48 (NAT64 local-use)
            }
            if ((b0 and 0xFE) == 0xFC) return true // fc00::/7 (unique local)
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true // fe80::/10 (link-local)
            if (b0 == 0xFF) return true // ff00::/8 (multicast)
            val isIpv4Translated = (0 until 8).all { bytes[it] == 0.toByte() } &&
                bytes[8] == 0xFF.toByte() &&
                bytes[9] == 0xFF.toByte() &&
                bytes[10] == 0.toByte() &&
                bytes[11] == 0.toByte()
            if (isIpv4Translated) return true // ::ffff:0:0:0/96 (IPv4-translated RFC 2765)
            val isIpv4Mapped = (0 until 10).all { bytes[it] == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() &&
                bytes[11] == 0xFF.toByte()
            val isIpv4Compatible = (0 until 12).all { bytes[it] == 0.toByte() }
            if (isIpv4Mapped || isIpv4Compatible) {
                return isBlockedIpv4(bytes.copyOfRange(12, 16))
            }
            return false
        }

        /** Faz parsing sintático de IPv4 canônico e formas BSD (decimal, octal, hex, 1..4 partes) sem DNS. */
        private fun parseIpv4Literal(host: String): ByteArray? {
            val parts = host.split('.')
            if (parts.isEmpty() || parts.size > 4) return null
            val values = LongArray(parts.size)
            for (i in parts.indices) {
                val part = parts[i]
                if (part.isEmpty()) return null
                val parsed = when {
                    part.startsWith("0x") -> {
                        val rawDigits = part.substring(2)
                        if (rawDigits.isEmpty() || rawDigits.any { it !in '0'..'9' && it !in 'a'..'f' }) {
                            return null
                        }
                        val digits = rawDigits.trimStart('0').ifEmpty { "0" }
                        if (digits.length > 8) return null
                        digits.toLong(16)
                    }
                    part.length > 1 && part.startsWith("0") -> {
                        if (part.any { it !in '0'..'7' }) return null
                        val digits = part.trimStart('0').ifEmpty { "0" }
                        if (digits.length > 11) return null
                        digits.toLong(8)
                    }
                    else -> {
                        if (part.any { it !in '0'..'9' }) return null
                        val digits = part.trimStart('0').ifEmpty { "0" }
                        if (digits.length > 10) return null
                        digits.toLong(10)
                    }
                }
                if (i < parts.lastIndex) {
                    if (parsed > 0xFFL) return null
                } else {
                    val maxLast = when (parts.size) {
                        4 -> 0xFFL
                        3 -> 0xFFFFL
                        2 -> 0xFFFFFFL
                        else -> 0xFFFFFFFFL
                    }
                    if (parsed > maxLast) return null
                }
                values[i] = parsed
            }
            val addr = when (parts.size) {
                4 -> (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
                3 -> (values[0] shl 24) or (values[1] shl 16) or values[2]
                2 -> (values[0] shl 24) or values[1]
                else -> values[0]
            }
            return byteArrayOf(
                ((addr ushr 24) and 0xFFL).toByte(),
                ((addr ushr 16) and 0xFFL).toByte(),
                ((addr ushr 8) and 0xFFL).toByte(),
                (addr and 0xFFL).toByte(),
            )
        }

        private fun parseCanonicalIpv4(value: String): ByteArray? {
            val parts = value.split('.')
            if (parts.size != 4) return null
            val out = ByteArray(4)
            for (i in 0 until 4) {
                val part = parts[i]
                if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
                if (part.length > 1 && part.startsWith("0")) return null
                val num = part.toInt()
                if (num > 255) return null
                out[i] = num.toByte()
            }
            return out
        }

        private fun parseIpv6Literal(address: String): ByteArray? {
            if (address.isEmpty() || address.contains('%')) return null
            val normalized = address.lowercase(Locale.ROOT)
            val halves = normalized.split("::")
            if (halves.size > 2) return null
            val hasCompression = halves.size == 2
            val leftParts = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
            val rightParts = if (hasCompression && halves[1].isNotEmpty()) halves[1].split(':') else emptyList()
            val leftGroups = parseIpv6Groups(leftParts, allowIpv4AtEnd = !hasCompression) ?: return null
            val rightGroups = parseIpv6Groups(rightParts, allowIpv4AtEnd = hasCompression) ?: return null
            val total = leftGroups.size + rightGroups.size
            val missing = if (hasCompression) {
                if (total >= 8) return null
                8 - total
            } else {
                if (total != 8) return null
                0
            }
            val groups = IntArray(8)
            var idx = 0
            for (g in leftGroups) groups[idx++] = g
            idx += missing
            for (g in rightGroups) groups[idx++] = g
            val bytes = ByteArray(16)
            for (i in 0 until 8) {
                bytes[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
                bytes[i * 2 + 1] = (groups[i] and 0xFF).toByte()
            }
            return bytes
        }

        private fun parseIpv6Groups(tokens: List<String>, allowIpv4AtEnd: Boolean): List<Int>? {
            val out = ArrayList<Int>(tokens.size + 1)
            for (i in tokens.indices) {
                val token = tokens[i]
                if (token.isEmpty()) return null
                if (token.contains('.')) {
                    if (!allowIpv4AtEnd || i != tokens.lastIndex) return null
                    val v4 = parseCanonicalIpv4(token) ?: return null
                    out.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                    out.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
                } else {
                    if (token.length > 4 || token.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
                    out.add(token.toInt(16))
                }
            }
            return out
        }

        internal fun resolveRedirectUri(current: URI, rawLocation: String?): URI {
            if (rawLocation.isNullOrBlank() ||
                rawLocation.length > MAX_REDIRECT_URL_LENGTH ||
                rawLocation.any { it.isWhitespace() || it.code < 32 }
            ) {
                throw UpdateDownloadException(UpdateDownloadFailure.INVALID_URL, "Missing or invalid redirect Location")
            }
            val resolved = try {
                current.resolve(rawLocation)
            } catch (e: Exception) {
                throw UpdateDownloadException(UpdateDownloadFailure.INVALID_URL, "Malformed redirect Location", e)
            }
            return validateDownloadUri(resolved.toASCIIString(), maxLength = MAX_REDIRECT_URL_LENGTH)
        }
    }
}

internal fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

internal fun parseSha256Hex(hex: String): ByteArray? {
    if (hex.length != 64) return null
    val out = ByteArray(32)
    for (i in 0 until 32) {
        val hi = hexDigit(hex[i * 2])
        val lo = hexDigit(hex[i * 2 + 1])
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

internal fun ByteArray.toLowerHex(): String {
    val digits = "0123456789abcdef"
    val chars = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        chars[i * 2] = digits[v ushr 4]
        chars[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(chars)
}

internal fun verifyFileSha256(file: File, expectedSha256Hex: String): Boolean {
    if (!file.isFile) return false
    val expected = parseSha256Hex(expectedSha256Hex) ?: return false
    return try {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        }
        constantTimeEquals(digest.digest(), expected)
    } catch (_: Exception) {
        false
    }
}

private fun hexDigit(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> 10 + (c - 'a')
    else -> -1
}
