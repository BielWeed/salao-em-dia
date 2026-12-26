package com.barberflow.app.update

import java.io.IOException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import javax.net.ssl.HttpsURLConnection

/** One explicit GET, bounded bytes/time, TLS platform trust, no redirects or credentials. */
class UpdateClient(
    private val configuration: UpdateConfiguration,
    private val open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) {
    private var connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS
    private var readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
    private var deadlineNanos: Long = DEFAULT_DEADLINE_NANOS

    constructor(
        configuration: UpdateConfiguration,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        deadlineNanos: Long,
        open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
    ) : this(configuration, open) {
        require(connectTimeoutMs > 0 && readTimeoutMs > 0 && deadlineNanos > 0L) {
            "Update timeouts must be positive"
        }
        this.connectTimeoutMs = connectTimeoutMs
        this.readTimeoutMs = readTimeoutMs
        this.deadlineNanos = deadlineNanos
    }

    fun check(packageName: String, currentVersion: Int, now: () -> Long = System::currentTimeMillis): VerifiedUpdate? =
        read(packageName, currentVersion, now).update

    /** Como [check], mas devolve também o `issuedAt` do manifesto lido (ver [ManifestReading]), com ou sem versão nova. */
    fun read(packageName: String, currentVersion: Int, now: () -> Long = System::currentTimeMillis): ManifestReading {
        val started = System.nanoTime()
        val bytes = try {
            val connection = open(URL(configuration.manifestUrl))
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = connectTimeoutMs
                connection.readTimeout = readTimeoutMs
                connection.requestMethod = "GET"
                connection.useCaches = false
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("User-Agent", UpdateDownloader.USER_AGENT)
                require(connection.responseCode == 200) { "Update endpoint unavailable" }
                require(connection.contentLengthLong <= UpdateVerifier.MAX_BYTES) { "Manifest too large" }
                connection.inputStream.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(2048)
                    while (true) {
                        val count = input.read(buffer)
                        require(System.nanoTime() - started <= deadlineNanos) { "Update deadline exceeded" }
                        if (count == -1) break
                        require(output.size() + count <= UpdateVerifier.MAX_BYTES) { "Manifest too large" }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
            } finally { connection.disconnect() }
        } catch (error: AssertionError) {
            throw IOException("HTTPS stack assertion failed", error)
        }
        val envelope = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (error: CharacterCodingException) {
            throw IOException("Update manifest is not valid UTF-8", error)
        }
        return UpdateVerifier(configuration).verifyReading(envelope, packageName, currentVersion, now())
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 15_000
        const val DEFAULT_READ_TIMEOUT_MS: Int = 15_000
        const val DEFAULT_DEADLINE_NANOS: Long = 30_000_000_000L
    }
}
