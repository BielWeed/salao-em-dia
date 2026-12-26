package com.barberflow.app.update

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateDownloaderTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    private fun updateFor(
        url: String = "https://github.com/barberflow/app/releases/download/v2/app.apk",
        bytes: ByteArray = "fake-apk-payload".toByteArray(),
        versionCode: Int = 6,
        hashOverride: String? = null,
    ): VerifiedUpdate = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.5.0",
        downloadUrl = url,
        sha256 = hashOverride ?: sha256(bytes),
        expiresAt = Long.MAX_VALUE,
    )

    private fun expectDownloadFailure(
        expected: UpdateDownloadFailure,
        block: () -> Unit,
    ) {
        try {
            block()
            fail("Expected UpdateDownloadException($expected)")
        } catch (ex: UpdateDownloadException) {
            assertEquals("Unexpected failure kind: ${ex.message}", expected, ex.failure)
        }
    }

    @Test(timeout = 30_000)
    fun `valid hash writes final apk removes part and sends no device identifying headers`() {
        val updatesDir = tempFolder.newFolder("updates")
        val payload = ByteArray(40_000) { (it % 251).toByte() }
        val update = updateFor(bytes = payload, versionCode = 6)
        lateinit var opened: FakeHttpsConnection

        val downloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { url ->
                FakeHttpsConnection(
                    url = url,
                    code = 200,
                    streamFactory = { ByteArrayInputStream(payload) },
                    declaredLength = payload.size.toLong(),
                ).also { opened = it }
            },
        )

        val file = downloader.download(update)
        assertEquals(File(updatesDir, "6.apk"), file)
        assertTrue(file.isFile)
        assertFalse(File(updatesDir, "6.apk.part").exists())
        assertArrayEquals(payload, file.readBytes())

        assertFalse(opened.instanceFollowRedirects)
        assertEquals("GET", opened.requestMethod)
        assertEquals(UpdateDownloader.CONNECT_TIMEOUT_MS, opened.connectTimeout)
        assertEquals(UpdateDownloader.READ_TIMEOUT_MS, opened.readTimeout)
        assertTrue(opened.disconnected)
        assertNull(opened.recordedRequestHeaders["Cookie"])
        assertNull(opened.recordedRequestHeaders["Authorization"])
        assertEquals(UpdateDownloader.USER_AGENT, opened.recordedRequestHeaders["User-Agent"])
    }

    @Test(timeout = 30_000)
    fun `wrong hash rejects download and deletes part file without creating apk`() {
        val updatesDir = tempFolder.newFolder("updates")
        val payload = "tampered-apk-bytes".toByteArray()
        val wrongHash = "0".repeat(64)
        val update = updateFor(bytes = payload, versionCode = 7, hashOverride = wrongHash)

        val downloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { url ->
                FakeHttpsConnection(
                    url = url,
                    code = 200,
                    streamFactory = { ByteArrayInputStream(payload) },
                    declaredLength = payload.size.toLong(),
                )
            },
        )

        expectDownloadFailure(UpdateDownloadFailure.HASH_MISMATCH) {
            downloader.download(update)
        }

        assertFalse("arquivo .part deve ser apagado", File(updatesDir, "7.apk.part").exists())
        assertFalse("arquivo .apk final não deve existir", File(updatesDir, "7.apk").exists())
    }

    @Test(timeout = 30_000)
    fun `http url userinfo and custom port are rejected before opening any connection`() {
        val updatesDir = tempFolder.newFolder("updates")
        var openedAny = false
        val downloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { url ->
                openedAny = true
                FakeHttpsConnection(url, 200)
            },
        )

        val badUrls = listOf(
            "http://github.com/barberflow/app.apk",
            "https://user:pass@github.com/barberflow/app.apk",
            "https://github.com:8443/barberflow/app.apk",
            "https://github.com/barberflow/app.apk#frag",
        )
        for (bad in badUrls) {
            expectDownloadFailure(UpdateDownloadFailure.INVALID_URL) {
                downloader.download(updateFor(url = bad))
            }
        }
        assertFalse("não deve abrir conexão para URL inválida", openedAny)
    }

    @Test(timeout = 30_000)
    fun `follows up to five https redirects manually across different hosts`() {
        val updatesDir = tempFolder.newFolder("updates")
        val payload = "redirected-github-release-apk".toByteArray()
        val urls = listOf(
            "https://github.com/org/repo/releases/download/v2/app.apk",
            "https://release-assets.githubusercontent.com/hop1",
            "https://cdn1.example.test/hop2",
            "https://cdn2.example.test/hop3",
            "https://cdn3.example.test/hop4",
            "https://cdn4.example.test/final.apk",
        )
        val visited = mutableListOf<String>()
        val connections = mutableListOf<FakeHttpsConnection>()

        val downloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { url ->
                val current = url.toString()
                visited.add(current)
                val idx = urls.indexOf(current)
                val conn = if (idx in 0 until 5) {
                    FakeHttpsConnection(
                        url = url,
                        code = 302,
                        headers = mapOf("Location" to urls[idx + 1]),
                    )
                } else {
                    FakeHttpsConnection(
                        url = url,
                        code = 200,
                        streamFactory = { ByteArrayInputStream(payload) },
                        declaredLength = payload.size.toLong(),
                    )
                }
                connections.add(conn)
                conn
            },
        )

        val file = downloader.download(updateFor(url = urls.first(), bytes = payload, versionCode = 8))
        assertEquals(urls, visited)
        assertArrayEquals(payload, file.readBytes())
        assertTrue(connections.all { it.disconnected && !it.instanceFollowRedirects })
    }

    @Test(timeout = 30_000)
    fun `redirect to http userinfo or non standard port is rejected without following`() {
        val updatesDir = tempFolder.newFolder("updates")
        val badLocations = listOf(
            "http://insecure.example.test/app.apk",
            "https://secret@cdn.example.test/app.apk",
            "https://cdn.example.test:8443/app.apk",
        )
        for (location in badLocations) {
            val visited = mutableListOf<String>()
            val downloader = UpdateDownloader(
                updatesDir = updatesDir,
                open = { url ->
                    visited.add(url.toString())
                    FakeHttpsConnection(
                        url = url,
                        code = 302,
                        headers = mapOf("Location" to location),
                    )
                },
            )
            expectDownloadFailure(UpdateDownloadFailure.INVALID_URL) {
                downloader.download(updateFor(versionCode = 9))
            }
            assertEquals("não deve seguir redirect para $location", 1, visited.size)
            assertFalse(File(updatesDir, "9.apk.part").exists())
        }
    }

    @Test(timeout = 30_000)
    fun `sixth redirect is rejected`() {
        val updatesDir = tempFolder.newFolder("updates")
        var step = 0
        val downloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { url ->
                step += 1
                FakeHttpsConnection(
                    url = url,
                    code = 302,
                    headers = mapOf("Location" to "https://cdn$step.example.test/next.apk"),
                )
            },
        )

        expectDownloadFailure(UpdateDownloadFailure.TOO_MANY_REDIRECTS) {
            downloader.download(updateFor(versionCode = 10))
        }
        // 1 inicial + 5 redirects = 6 conexões; a 6ª resposta 302 (6º redirect) é recusada.
        assertEquals(6, step)
        assertFalse(File(updatesDir, "10.apk.part").exists())
    }

    @Test(timeout = 30_000)
    fun `declared size over 150 MB aborts before reading body`() {
        val updatesDir = tempFolder.newFolder("updates")
        lateinit var opened: FakeHttpsConnection
        val downloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { url ->
                FakeHttpsConnection(
                    url = url,
                    code = 200,
                    declaredLength = UpdateDownloader.MAX_APK_BYTES + 1L,
                ).also { opened = it }
            },
        )

        expectDownloadFailure(UpdateDownloadFailure.TOO_LARGE) {
            downloader.download(updateFor(versionCode = 11))
        }
        assertFalse("não deve ler corpo quando Content-Length já passa de 150 MB", opened.bodyRead)
        assertTrue(opened.disconnected)
        assertFalse(File(updatesDir, "11.apk.part").exists())
    }

    @Test(timeout = 30_000)
    fun `stream exceeding 150 MB aborts and deletes part file`() {
        val updatesDir = tempFolder.newFolder("updates")
        val overLimitBytes = UpdateDownloader.MAX_APK_BYTES + 1L
        val downloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { url ->
                FakeHttpsConnection(
                    url = url,
                    code = 200,
                    streamFactory = { ZeroGeneratorInputStream(overLimitBytes) },
                    declaredLength = -1L,
                )
            },
        )

        expectDownloadFailure(UpdateDownloadFailure.TOO_LARGE) {
            downloader.download(updateFor(versionCode = 12))
        }
        assertFalse("arquivo .part deve ser apagado ao exceder 150 MB", File(updatesDir, "12.apk.part").exists())
        assertFalse(File(updatesDir, "12.apk").exists())
    }

    @Test(timeout = 30_000)
    fun `progress callback is invoked with increasing bytes and total`() {
        val updatesDir = tempFolder.newFolder("updates")
        val payload = ByteArray(50_000) { (it % 127).toByte() }
        val update = updateFor(bytes = payload, versionCode = 13)
        val events = mutableListOf<DownloadProgress>()

        val downloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { url ->
                FakeHttpsConnection(
                    url = url,
                    code = 200,
                    streamFactory = { ChunkedInputStream(payload, chunkSize = 10_000) },
                    declaredLength = payload.size.toLong(),
                )
            },
        )

        downloader.download(update, onProgress = { events.add(it) })

        assertTrue("progresso deve ser chamado várias vezes", events.size >= 5)
        assertEquals(payload.size.toLong(), events.last().bytesDownloaded)
        assertEquals(payload.size.toLong(), events.last().totalBytes)
        for (i in 1 until events.size) {
            assertTrue(events[i].bytesDownloaded > events[i - 1].bytesDownloaded)
        }
    }

    @Test(timeout = 30_000)
    fun `exceeding ten minute deadline aborts and cleans part file`() {
        val updatesDir = tempFolder.newFolder("updates")
        val payload = ByteArray(32_768) { 1 }
        var clockNanos = 0L
        val downloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { url ->
                FakeHttpsConnection(
                    url = url,
                    code = 200,
                    streamFactory = {
                        object : InputStream() {
                            private var sent = false
                            override fun read(): Int = -1
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (!sent) {
                                    sent = true
                                    b[off] = 1
                                    clockNanos += UpdateDownloader.DOWNLOAD_DEADLINE_NANOS + 1L
                                    return 1
                                }
                                return -1
                            }
                        }
                    },
                    declaredLength = payload.size.toLong(),
                )
            },
            nowNanos = { clockNanos },
        )

        expectDownloadFailure(UpdateDownloadFailure.TIMEOUT) {
            downloader.download(updateFor(bytes = payload, versionCode = 14))
        }
        assertFalse(File(updatesDir, "14.apk.part").exists())
    }

    @Test(timeout = 30_000)
    fun `private loopback link-local multicast and local hostnames are rejected in initial urls and redirects`() {
        val updatesDir = tempFolder.newFolder("updates-ssrf")
        val blockedHosts = listOf(
            "127.0.0.1",
            "127.255.255.254",
            "169.254.169.254",
            "10.0.0.1",
            "192.168.1.1",
            "172.16.0.1",
            "172.31.255.255",
            "0.0.0.0",
            "224.0.0.1",
            "255.255.255.255",
            "localhost",
            "localhost.",
            "LOCALHOST",
            "sub.localhost",
            "nas.local",
            "nas.local.",
            "[::1]",
            "[0:0:0:0:0:0:0:1]",
            "[::]",
            "[::ffff:127.0.0.1]",
            "[::ffff:7f00:1]",
            "[::ffff:169.254.169.254]",
            "[fe80::1]",
            "[fe80::1%25wlan0]",
            "[fc00::1]",
            "[fd12:3456::1]",
            "[ff02::1]",
            "127.1",
            "0177.0.0.1",
            "0x7f000001",
            "2130706433",
            "0x00000000007f000001",
            "00000000000000177.0.0.1",
            "00000000000000012.0.0.1",
            "100.64.0.1",
            "100.127.255.255",
            "192.0.0.1",
            "192.0.0.255",
            "198.18.0.1",
            "198.19.255.255",
            "[::ffff:0:127.0.0.1]",
            "[::ffff:0:1.1.1.1]",
            "[64:ff9b::127.0.0.1]",
            "[64:ff9b::1.1.1.1]",
            "[64:ff9b:1::1]",
            "[2002:7f00:0001::]",
            "[100::1]",
        )

        var openedInitial = false
        val initialDownloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { url ->
                openedInitial = true
                FakeHttpsConnection(url, 200)
            },
        )
        for (host in blockedHosts) {
            expectDownloadFailure(UpdateDownloadFailure.INVALID_URL) {
                initialDownloader.download(updateFor(url = "https://$host/app.apk", versionCode = 15))
            }
        }
        assertFalse("URL inicial proibida não pode abrir conexão", openedInitial)

        val blockedLocations = blockedHosts.map { "https://$it/app.apk" } + "//127.0.0.1/app.apk"
        for (location in blockedLocations) {
            val visited = mutableListOf<String>()
            val downloader = UpdateDownloader(
                updatesDir = updatesDir,
                open = { url ->
                    visited.add(url.toString())
                    FakeHttpsConnection(
                        url = url,
                        code = 302,
                        headers = mapOf("Location" to location),
                    )
                },
            )
            expectDownloadFailure(UpdateDownloadFailure.INVALID_URL) {
                downloader.download(updateFor(versionCode = 16))
            }
            assertEquals("não deve seguir redirect SSRF para $location", 1, visited.size)
            assertFalse(File(updatesDir, "16.apk.part").exists())
        }

        val allowedUrls = listOf(
            "https://github.com/org/repo/releases/download/v1/app.apk",
            "https://1.1.1.1/app.apk",
            "https://172.15.255.255/app.apk",
            "https://172.32.0.1/app.apk",
            "https://192.167.1.1/app.apk",
            "https://169.253.0.1/app.apk",
            "https://100.63.255.255/app.apk",
            "https://100.128.0.0/app.apk",
            "https://192.0.1.1/app.apk",
            "https://198.17.255.255/app.apk",
            "https://198.20.0.1/app.apk",
            "https://[2606:4700:4700::1111]/app.apk",
            "https://[64:ff9c::1]/app.apk",
            "https://[64:ff9b:2::1]/app.apk",
            "https://[2003::1]/app.apk",
            "https://[100:0:0:1::1]/app.apk",
            "https://mylocal.example.com/app.apk",
            "https://localhost.example.com/app.apk",
        )
        for (url in allowedUrls) {
            assertEquals(url, UpdateDownloader.validateDownloadUri(url).toASCIIString())
        }
    }

    private class ChunkedInputStream(
        private val data: ByteArray,
        private val chunkSize: Int,
    ) : InputStream() {
        private var offset = 0

        override fun read(): Int = if (offset < data.size) data[offset++].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (offset >= data.size) return -1
            val toCopy = minOf(len, chunkSize, data.size - offset)
            System.arraycopy(data, offset, b, off, toCopy)
            offset += toCopy
            return toCopy
        }
    }

    private class ZeroGeneratorInputStream(private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            remaining -= 1L
            return 0
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val count = minOf(len.toLong(), remaining).toInt()
            b.fill(0, off, off + count)
            remaining -= count.toLong()
            return count
        }
    }

    private class FakeHttpsConnection(
        url: URL,
        private val code: Int,
        private val streamFactory: () -> InputStream = { ByteArrayInputStream(ByteArray(0)) },
        private val declaredLength: Long = -1L,
        private val headers: Map<String, String> = emptyMap(),
    ) : HttpsURLConnection(url) {
        var disconnected = false
        var bodyRead = false
        val recordedRequestHeaders = LinkedHashMap<String, String>()

        override fun setRequestProperty(key: String, value: String) {
            recordedRequestHeaders[key] = value
            super.setRequestProperty(key, value)
        }

        override fun getResponseCode(): Int = code
        override fun getContentLengthLong(): Long = declaredLength
        override fun getHeaderField(name: String?): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        override fun getInputStream(): InputStream {
            bodyRead = true
            return streamFactory()
        }

        override fun disconnect() {
            disconnected = true
        }

        override fun usingProxy(): Boolean = false
        override fun connect() = Unit
        override fun getCipherSuite(): String = "TEST_ONLY"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
}
