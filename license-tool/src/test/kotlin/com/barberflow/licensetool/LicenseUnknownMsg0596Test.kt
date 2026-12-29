package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import com.sun.nio.file.ExtendedOpenOption
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LicenseUnknownMsg0596Test {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val fixedNow: Instant = Instant.parse("2026-12-27T15:00:00Z")
    private val deviceId: UUID = UUID.fromString("10000000-0000-4000-8000-000000000596")
    private val deviceCode: String = DeviceCode.format(deviceId)
    private val maxLineChars = 200_000

    private fun newVault(name: String): File {
        val dir = File(tempFolder.root, name)
        KeyVault(dir).create("sed-unknown-0596")
        return dir
    }

    private fun runGenerateTrial(dir: File): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runCli(
            args = arrayOf("gerar", "--teste", deviceCode, "--pasta", dir.absolutePath),
            out = PrintStream(out, true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        return Triple(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun assertDoesNotClaimGenerated(errText: String) {
        assertFalse("stderr não pode dizer 'gerado mesmo assim': $errText", errText.contains("gerado mesmo assim", ignoreCase = true))
        val withoutNegation = errText.replace("nenhum código foi gerado", "", ignoreCase = true)
        assertFalse("stderr não pode dizer 'foi gerado': $errText", withoutNegation.contains("foi gerado", ignoreCase = true))
        assertFalse("stderr não pode dizer 'será gerado': $errText", errText.contains("será gerado", ignoreCase = true))
    }

    @Test
    fun cli_gerarTeste_conflictingSepDirectiveDoesNotClaimGeneratedAndPreservesBytes() {
        val dir = newVault("cofre-sep-conflito-0596")
        val register = File(dir, KeyVault.REGISTER_FILE)
        val initialBytes = "sep=;\r\nsep=,\r\ndata;cliente;codigo_ativacao\r\n".toByteArray(Charsets.UTF_8)
        register.writeBytes(initialBytes)

        assertEquals(TrialHistory.Unknown, KeyVault(dir).previousTrials(deviceId))
        val (code, outText, errText) = runGenerateTrial(dir)

        assertEquals(1, code)
        assertEquals("", outText)
        assertTrue(errText, errText.contains("Não consegui conferir"))
        assertTrue(errText, errText.contains("sep="))
        assertDoesNotClaimGenerated(errText)
        assertArrayEquals(initialBytes, register.readBytes())
        assertFalse(File(dir, KeyVault.REGISTER_BACKUP_FILE).exists())
    }

    @Test
    fun cli_gerarTeste_utf32RegisterDoesNotClaimGeneratedAndPreservesBytes() {
        val dir = newVault("cofre-utf32-0596")
        val register = File(dir, KeyVault.REGISTER_FILE)
        val initialBytes = byteArrayOf(
            0xFF.toByte(),
            0xFE.toByte(),
            0x00,
            0x00,
            'a'.code.toByte(),
            0x00,
            0x00,
            0x00,
        )
        register.writeBytes(initialBytes)

        assertEquals(TrialHistory.Unknown, KeyVault(dir).previousTrials(deviceId))
        val (code, outText, errText) = runGenerateTrial(dir)

        assertEquals(1, code)
        assertEquals("", outText)
        assertTrue(errText, errText.contains("Não consegui conferir"))
        assertTrue(errText, errText.contains("UTF-32"))
        assertDoesNotClaimGenerated(errText)
        assertArrayEquals(initialBytes, register.readBytes())
        assertFalse(File(dir, KeyVault.REGISTER_BACKUP_FILE).exists())
    }

    @Test
    fun cli_gerarTeste_oversizedFirstLineFailsClosedWithoutCommaFallbackAndDoesNotClaimGenerated() {
        val cases = listOf(
            "utf8-primeira-linha" to ("A".repeat(maxLineChars + 1) + ";col2\n").toByteArray(Charsets.UTF_8),
            "utf8-sep-depois-longa" to ("sep=;\r\n" + "A".repeat(maxLineChars + 1) + ";col2\r\n").toByteArray(Charsets.UTF_8),
            "utf8-espacos-longa" to (" ".repeat(maxLineChars + 1) + "\ndata;cliente;codigo_ativacao\n").toByteArray(Charsets.UTF_8),
            "utf16le-primeira-linha" to (
                byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                    ("A".repeat(maxLineChars + 1) + ";col2\n").toByteArray(Charsets.UTF_16LE)
                ),
            "utf8-eof-sem-quebra" to ("A".repeat(maxLineChars + 1)).toByteArray(Charsets.UTF_8),
        )

        for ((label, bytes) in cases) {
            val dir = newVault("cofre-$label")
            val register = File(dir, KeyVault.REGISTER_FILE)
            register.writeBytes(bytes)

            val recordError = assertThrows(label, IllegalStateException::class.java) {
                KeyVault(dir).record(deviceCode, "lic-bad", "tok.bad.sig", emitidoEm = fixedNow)
            }
            assertTrue("$label: ${recordError.message}", recordError.message!!.contains("limite"))
            assertArrayEquals("$label: bytes originais preservados após record()", bytes, register.readBytes())
            assertFalse("$label: não pode criar .bak", File(dir, KeyVault.REGISTER_BACKUP_FILE).exists())

            assertEquals(label, TrialHistory.Unknown, KeyVault(dir).previousTrials(deviceId))
            val (code, outText, errText) = runGenerateTrial(dir)
            assertEquals(label, 1, code)
            assertEquals(label, "", outText)
            assertTrue("$label: $errText", errText.contains("Não consegui conferir"))
            assertTrue("$label: $errText", errText.contains("limite"))
            assertDoesNotClaimGenerated(errText)
            assertArrayEquals("$label: bytes originais preservados após CLI", bytes, register.readBytes())
            assertFalse("$label: não pode criar .bak após CLI", File(dir, KeyVault.REGISTER_BACKUP_FILE).exists())
        }

        // Borda exata: 200.000 chars ainda detectam ';'; 200.001 chars já retornam LineTooLong.
        val exactFile = File(tempFolder.root, "exato-200k.csv")
        exactFile.writeBytes(("A".repeat(maxLineChars - 1) + ";\r\n").toByteArray(Charsets.UTF_8))
        FileChannel.open(exactFile.toPath(), StandardOpenOption.READ).use { channel ->
            assertEquals(
                RegisterCsvReader.DelimiterDetection.Found(';'),
                RegisterCsvReader.detectDelimiter(channel, channel.size(), isUtf16 = false, charset = Charsets.UTF_8),
            )
        }
        val overByOneFile = File(tempFolder.root, "exato-200k-mais-1.csv")
        overByOneFile.writeBytes(("A".repeat(maxLineChars) + ";\r\n").toByteArray(Charsets.UTF_8))
        FileChannel.open(overByOneFile.toPath(), StandardOpenOption.READ).use { channel ->
            assertEquals(
                RegisterCsvReader.DelimiterDetection.LineTooLong,
                RegisterCsvReader.detectDelimiter(channel, channel.size(), isUtf16 = false, charset = Charsets.UTF_8),
            )
        }
        val overFile = File(tempFolder.root, "acima-200k.csv")
        overFile.writeBytes(("A".repeat(maxLineChars + 1) + ";\r\n").toByteArray(Charsets.UTF_8))
        FileChannel.open(overFile.toPath(), StandardOpenOption.READ).use { channel ->
            assertEquals(
                RegisterCsvReader.DelimiterDetection.LineTooLong,
                RegisterCsvReader.detectDelimiter(channel, channel.size(), isUtf16 = false, charset = Charsets.UTF_8),
            )
        }
    }

    @Test
    fun cli_gerarTeste_unknownHistoryWhenSecondLineTooLongPrintsWarningAfterRecordSucceeds() {
        val dir = newVault("cofre-unknown-ok-0596")
        val register = File(dir, KeyVault.REGISTER_FILE)
        val initialBytes = (
            "${KeyVault.CSV_HEADER}\n" +
                "2026-12-01T10:00:00Z,${"A".repeat(maxLineChars + 1)},COD,lic,,teste,\n"
            ).toByteArray(Charsets.UTF_8)
        register.writeBytes(initialBytes)

        assertEquals(TrialHistory.Unknown, KeyVault(dir).previousTrials(deviceId))
        val (code, outText, errText) = runGenerateTrial(dir)
        val token = outText.trim()

        assertEquals(errText, 0, code)
        assertEquals(3, token.split('.').size)
        assertTrue(
            errText,
            errText.contains("Não consegui conferir no registro.csv se este aparelho já fez teste antes. O código foi gerado mesmo assim."),
        )
        assertTrue(errText, errText.contains("Teste grátis vence em"))
        assertFalse(errText, errText.contains("será gerado", ignoreCase = true))
        assertTrue(register.readText(Charsets.UTF_8).contains(token))
        assertArrayEquals(initialBytes, File(dir, KeyVault.REGISTER_BACKUP_FILE).readBytes())
    }

    @Test
    fun cli_gerarTeste_unknownHistoryWhenBackupBlockedDoesNotClaimGenerated() {
        // Diretório no lugar de registro.csv.bak gera RegisterBackupException em KeyVault.record(),
        // exibindo erro específico de cópia de segurança (sem culpar Excel/registro.csv travado).
        val dir = newVault("cofre-unknown-bak-dir-0596")
        val register = File(dir, KeyVault.REGISTER_FILE)
        val initialBytes = (
            "${KeyVault.CSV_HEADER}\n" +
                "2026-12-01T10:00:00Z,${"A".repeat(maxLineChars + 1)},COD,lic,,teste,\n"
            ).toByteArray(Charsets.UTF_8)
        register.writeBytes(initialBytes)
        assertTrue(File(dir, KeyVault.REGISTER_BACKUP_FILE).mkdirs())

        assertEquals(TrialHistory.Unknown, KeyVault(dir).previousTrials(deviceId))
        val (code, outText, errText) = runGenerateTrial(dir)

        assertEquals(1, code)
        assertEquals("", outText)
        assertTrue(errText, errText.contains("Não consegui conferir no registro.csv se este aparelho já fez teste antes."))
        assertTrue(
            errText,
            errText.contains("Não foi possível criar ou atualizar a cópia de segurança registro.csv.bak. Nenhum código foi gerado."),
        )
        assertFalse(errText, errText.contains("está aberto em outro programa"))
        assertFalse(errText, errText.contains("Excel"))
        assertDoesNotClaimGenerated(errText)
        assertArrayEquals(initialBytes, register.readBytes())
        assertTrue(
            "não pode sobrar arquivo .tmp após falha no backup",
            dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") },
        )
    }

    @Test
    fun cli_gerarTeste_unknownHistoryWhenRegisterLockedOnWindowsDoesNotClaimGenerated() {
        Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val dir = newVault("cofre-unknown-lock-0596")
        val register = File(dir, KeyVault.REGISTER_FILE)
        val initialBytes = (
            "${KeyVault.CSV_HEADER}\n" +
                "2026-12-01T10:00:00Z,${"A".repeat(maxLineChars + 1)},COD,lic,,teste,\n"
            ).toByteArray(Charsets.UTF_8)
        register.writeBytes(initialBytes)

        assertEquals(TrialHistory.Unknown, KeyVault(dir).previousTrials(deviceId))
        val (code, outText, errText) = Files.newByteChannel(
            register.toPath(),
            StandardOpenOption.READ,
            ExtendedOpenOption.NOSHARE_WRITE,
        ).use {
            runGenerateTrial(dir)
        }

        assertEquals(1, code)
        assertEquals("", outText)
        assertTrue(errText, errText.contains("Não consegui conferir"))
        assertTrue(errText, errText.contains("Excel"))
        assertDoesNotClaimGenerated(errText)
        assertArrayEquals(initialBytes, register.readBytes())
    }
}
