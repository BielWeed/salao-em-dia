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

        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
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
            return uri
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
