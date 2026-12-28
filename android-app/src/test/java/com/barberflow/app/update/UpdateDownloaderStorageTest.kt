package com.barberflow.app.update

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateDownloaderStorageTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val samplePayload = "barber-flow-apk-payload-for-download-tests".toByteArray(Charsets.UTF_8)
    private val sampleSha256 = MessageDigest.getInstance("SHA-256").digest(samplePayload).toLowerHex()

    private fun sampleUpdate(versionCode: Int = 8) = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.6.0",
        downloadUrl = "https://updates.example.test/v$versionCode.apk",
        sha256 = sampleSha256,
        expiresAt = 2_000_000_000_000L,
    )

    @Test(timeout = 30_000)
    fun `disk full during write is reported as STORAGE_ERROR and maps to STORAGE_FULL`() {
        val updatesDir = tempFolder.newFolder("updates-write-enospc")
        val connection = FakeHttpsConnection(
            bodyStream = ByteArrayInputStream(samplePayload),
            contentLengthValue = samplePayload.size.toLong(),
        )
        val downloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { connection },
            openOutput = {
                object : OutputStream() {
                    override fun write(b: Int) {
                        throw IOException("No space left on device")
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        throw IOException("No space left on device")
                    }
                }
            },
        )

        try {
            downloader.download(sampleUpdate(versionCode = 8))
            fail("Esperava UpdateDownloadException(STORAGE_ERROR)")
        } catch (error: UpdateDownloadException) {
            assertEquals(UpdateDownloadFailure.STORAGE_ERROR, error.failure)
            assertEquals(UpdateFailureReason.STORAGE_FULL, classifyDownloadFailure(error))
            assertEquals(
                "Não deu certo: falta espaço livre no celular. Libere espaço e tente de novo.",
                formatInstallFailureMessage(classifyDownloadFailure(error)),
            )
        }
        assertTrue(connection.disconnected)
        assertFalse(File(updatesDir, "8.apk.part").exists())
        assertFalse(File(updatesDir, "8.apk").exists())
    }

    @Test(timeout = 30_000)
    fun `disk full during flush or opening part file is reported as STORAGE_ERROR`() {
        val updatesDir = tempFolder.newFolder("updates-flush-open")

        // 1) Falha de I/O durante flush() no destino local.
        val flushDownloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = {
                FakeHttpsConnection(
                    bodyStream = ByteArrayInputStream(samplePayload),
                    contentLengthValue = samplePayload.size.toLong(),
                )
            },
            openOutput = {
                object : OutputStream() {
                    override fun write(b: Int) = Unit
                    override fun write(b: ByteArray, off: Int, len: Int) = Unit
                    override fun flush() {
                        throw IOException("No space left on device")
                    }
                }
            },
        )
        try {
            flushDownloader.download(sampleUpdate(versionCode = 9))
            fail("Esperava STORAGE_ERROR no flush()")
        } catch (error: UpdateDownloadException) {
            assertEquals(UpdateDownloadFailure.STORAGE_ERROR, error.failure)
        }

        // 2) Falha real ao abrir FileOutputStream(partFile) (sem injetar openOutput).
        val blockingPartDir = File(updatesDir, "10.apk.part").apply { mkdirs() }
        File(blockingPartDir, "blocker").writeText("occupied")
        val openDownloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = {
                FakeHttpsConnection(
                    bodyStream = ByteArrayInputStream(samplePayload),
                    contentLengthValue = samplePayload.size.toLong(),
                )
            },
        )
        try {
            openDownloader.download(sampleUpdate(versionCode = 10))
            fail("Esperava STORAGE_ERROR ao abrir FileOutputStream(partFile)")
        } catch (error: UpdateDownloadException) {
            assertEquals(UpdateDownloadFailure.STORAGE_ERROR, error.failure)
        }
    }

    @Test(timeout = 30_000)
    fun `network read IOException remains NETWORK_ERROR rather than storage error`() {
        val updatesDir = tempFolder.newFolder("updates-net-error")
        val brokenNetworkStream = object : InputStream() {
            override fun read(): Int = throw IOException("Connection reset")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("Connection reset")
        }
        val downloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = {
                FakeHttpsConnection(
                    bodyStream = brokenNetworkStream,
                    contentLengthValue = samplePayload.size.toLong(),
                )
            },
        )

        try {
            downloader.download(sampleUpdate(versionCode = 11))
            fail("Esperava NETWORK_ERROR em falha de leitura da rede")
        } catch (error: UpdateDownloadException) {
            assertEquals(UpdateDownloadFailure.NETWORK_ERROR, error.failure)
            assertEquals(UpdateFailureReason.DOWNLOAD_NETWORK, classifyDownloadFailure(error))
        }
        assertFalse(File(updatesDir, "11.apk.part").exists())
    }

    @Test(timeout = 30_000)
    fun `assertion error from HTTPS stack during open or read becomes NETWORK_ERROR and deletes part file`() {
        val updatesDir = tempFolder.newFolder("updates-https-assertion")

        val openAssertionDownloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { throw AssertionError("getsockname failed: EBADF") },
        )
        try {
            openAssertionDownloader.download(sampleUpdate(versionCode = 12))
            fail("Esperava UpdateDownloadException(NETWORK_ERROR) ao capturar AssertionError em open()")
        } catch (error: UpdateDownloadException) {
            assertEquals(UpdateDownloadFailure.NETWORK_ERROR, error.failure)
            assertTrue(error.cause is AssertionError)
            assertEquals(UpdateFailureReason.DOWNLOAD_NETWORK, classifyDownloadFailure(error))
        }
        assertFalse(File(updatesDir, "12.apk.part").exists())

        val readAssertionStream = object : InputStream() {
            override fun read(): Int = throw AssertionError("ssl read assertion")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw AssertionError("ssl read assertion")
        }
        val connection = FakeHttpsConnection(
            bodyStream = readAssertionStream,
            contentLengthValue = samplePayload.size.toLong(),
        )
        val readAssertionDownloader = UpdateDownloader(
            updatesDir = updatesDir,
            open = { connection },
        )
        try {
            readAssertionDownloader.download(sampleUpdate(versionCode = 13))
            fail("Esperava UpdateDownloadException(NETWORK_ERROR) ao capturar AssertionError em read()")
        } catch (error: UpdateDownloadException) {
            assertEquals(UpdateDownloadFailure.NETWORK_ERROR, error.failure)
            assertTrue(error.cause is AssertionError)
            assertEquals(UpdateFailureReason.DOWNLOAD_NETWORK, classifyDownloadFailure(error))
        }
        assertTrue(connection.disconnected)
        assertFalse(File(updatesDir, "13.apk.part").exists())
    }

    private class FakeHttpsConnection(
        private val responseCodeValue: Int = 200,
        private val bodyStream: InputStream,
        private val contentLengthValue: Long = -1L,
    ) : HttpsURLConnection(URL("https://updates.example.test/app.apk")) {
        var disconnected = false
        override fun getResponseCode(): Int = responseCodeValue
        override fun getContentLengthLong(): Long = contentLengthValue
        override fun getInputStream(): InputStream = bodyStream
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
